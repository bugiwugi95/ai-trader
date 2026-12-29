package trader.ai;

import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

import static trader.ai.AiDecisionService.RESERVE;

@Service
public final class GigaChatQueue {
  static final int CAPACITY = 16;
  public record Key(String portfolio, Mode mode, Model model, Purpose purpose, UUID snapshot) {}
  public record Answer(long decisionId, AiProvider.Reply reply) {}
  private record Job(Key key, String prompt, Instant expires, CompletableFuture<Answer> result) {}

  private final AiProvider provider;
  private final TradingProperties properties;
  private final DecisionRepository decisions;
  private final Deque<Job> trading = new ArrayDeque<>();
  private final Deque<Job> research = new ArrayDeque<>();
  private final Set<Key> keys = new HashSet<>();
  private Thread worker;
  private boolean closed;
  private int tradingStreak, planningStreak;

  public GigaChatQueue(AiProvider provider, TradingProperties properties, DecisionRepository decisions) {
    this.provider = provider;
    this.properties = properties;
    this.decisions = decisions;
  }

  public CompletableFuture<Answer> submit(Key key, String prompt, Instant validUntil) {
    Job dropped = null;
    CompletableFuture<Answer> result;
    synchronized (this) {
      if (properties.demo() || closed || key.snapshot == null || key.purpose == null
          || key.model == null || prompt.isBlank() || prompt.length() > (key.mode == Mode.MULTI_AGENT ? 12000 : 4096))
        throw new RejectedExecutionException();
      long millis = Math.min(95_000, Duration.between(Instant.now(), validUntil).toMillis());
      if (millis <= 0) throw new RejectedExecutionException("Задача устарела");
      purge(trading);
      purge(research);
      if (keys.contains(key)) throw new RejectedExecutionException("Повторная задача");
      if (trading.size() + research.size() >= CAPACITY) {
        if (key.purpose != Purpose.TRADING || research.isEmpty()) throw new RejectedExecutionException();
        dropped = research.removeLast();
        keys.remove(dropped.key);
      }
      result = new CompletableFuture<Answer>().orTimeout(millis, TimeUnit.MILLISECONDS);
      keys.add(key);
      var job = new Job(key,prompt,validUntil,result);
      if (key.purpose == Purpose.RESEARCH) research.addLast(job);
      else trading.addLast(job);
      if (worker == null) worker = Thread.ofVirtual().name("gigachat").start(this::drain);
    }
    // CompletableFuture cancellation can invoke caller callbacks synchronously.
    if (dropped != null) dropped.result.cancel(false);
    return result;
  }

  private void purge(Deque<Job> jobs) {
    jobs.removeIf(job -> job.result.isDone() && keys.remove(job.key));
  }

  // FIFO within priority. After four planners give the oldest waiting trade a turn.
  private Job nextTrade() {
    if (planningStreak < 4) {
      for (var it = trading.iterator(); it.hasNext();) {
        var job = it.next();
        var key = job.key;
        if (key.mode == Mode.MULTI_AGENT && (key.model == Model.ULTRA || key.model == Model.MAX)) {
          planningStreak++;
          it.remove();
          return job;
        }
      }
    }
    planningStreak = 0;
    return trading.poll();
  }

  private void drain() {
    while (true) {
      Job job;
      synchronized (this) {
        boolean serveResearch = !research.isEmpty() && (trading.isEmpty() || tradingStreak>=4);
        job = serveResearch ? research.poll() : nextTrade();
        tradingStreak = serveResearch || job==null ? 0 : Math.min(4,tradingStreak+1);
        if (job == null) {
          worker = null;
          return;
        }
      }
      try {
        if (job.result.isDone()) continue;
        if (!Instant.now().isBefore(job.expires)) throw new TimeoutException();
        Answer answer = request(job);
        if (!Instant.now().isBefore(job.expires)) throw new TimeoutException();
        job.result.complete(answer);
      } catch (Exception e) {
        job.result.completeExceptionally(e);
      } finally {
        synchronized (this) {
          keys.remove(job.key);
        }
      }
    }
  }

  private Answer request(Job job) throws TimeoutException {
    Key k = job.key;
    if (properties.tokenLimit(k.model,k.purpose)<RESERVE || properties.totalLimit()<RESERVE)
      throw new AiDecisionService.TokenLimitException();
    if (k.mode==Mode.MULTI_AGENT && (decisions.used() > properties.totalLimit()-RESERVE
        || decisions.used(k.model.id,k.purpose)>properties.tokenLimit(k.model,k.purpose)-RESERVE))
      throw new AiDecisionService.TokenLimitException();
    int reserve = k.mode == Mode.MULTI_AGENT
        ? Math.max(RESERVE, Math.addExact(provider.promptTokens(k.model,job.prompt),512)) : RESERVE;
    if (job.result.isDone() || !Instant.now().isBefore(job.expires)) throw new TimeoutException();
    long id = decisions.reserve(k.portfolio, k.model.id, k.mode, k.purpose, properties.totalLimit(),
        properties.tokenLimit(k.model, k.purpose), reserve, k.snapshot)
        .orElseThrow(AiDecisionService.TokenLimitException::new);
    if (job.result.isDone() || !Instant.now().isBefore(job.expires)) {
      decisions.tokens(id, 0);
      throw new TimeoutException();
    }
    try {
      var reply = provider.ask(k.model, job.prompt);
      if (reply.tokens() < 1) throw new InvalidDecisionException("Неизвестен расход токенов");
      decisions.tokens(id, reply.tokens());
      if (reply.tokens() > reserve) throw new InvalidDecisionException("Ответ превысил резерв токенов");
      if (!reply.complete()) throw new InvalidDecisionException("Генерация не завершена");
      if (job.result.isDone() || !Instant.now().isBefore(job.expires)) {
        decisions.reject(id, "Ответ устарел");
        throw new TimeoutException();
      }
      if (k.mode != Mode.MULTI_AGENT && k.purpose == Purpose.RESEARCH) decisions.complete(id, "Исследование", "{}");
      return new Answer(id, reply);
    } catch (InvalidDecisionException e) {
      decisions.reject(id, e.getMessage());
      throw e;
    }
  }

  @PreDestroy
  synchronized void shutdown() {
    closed = true;
    for (var jobs : List.of(trading, research)) {
      for (Job job : jobs) job.result.cancel(false);
      jobs.clear();
    }
    if (worker != null) worker.interrupt();
  }
}
