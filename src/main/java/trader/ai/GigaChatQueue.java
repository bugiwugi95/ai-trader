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
          || key.model == null || prompt.isBlank() || prompt.length() > 4096)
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
      (key.purpose == Purpose.TRADING ? trading : research)
          .addLast(new Job(key, prompt, validUntil, result));
      if (worker == null) worker = Thread.ofVirtual().name("gigachat").start(this::drain);
    }
    // CompletableFuture cancellation can invoke caller callbacks synchronously.
    if (dropped != null) dropped.result.cancel(false);
    return result;
  }

  private void purge(Deque<Job> jobs) {
    jobs.removeIf(job -> job.result.isDone() && keys.remove(job.key));
  }

  private void drain() {
    while (true) {
      Job job;
      synchronized (this) {
        job = trading.isEmpty() ? research.poll() : trading.poll();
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
    long id = decisions.reserve(k.portfolio, k.model.id, k.mode, k.purpose, properties.totalLimit(),
        properties.tokenLimit(k.model, k.purpose), RESERVE, k.snapshot)
        .orElseThrow(AiDecisionService.TokenLimitException::new);
    if (job.result.isDone() || !Instant.now().isBefore(job.expires)) {
      decisions.tokens(id, 0);
      throw new TimeoutException();
    }
    try {
      var reply = provider.ask(k.model, job.prompt);
      if (reply.tokens() < 1) throw new InvalidDecisionException("Неизвестен расход токенов");
      decisions.tokens(id, reply.tokens());
      if (reply.tokens() > RESERVE) throw new InvalidDecisionException("Ответ превысил резерв токенов");
      if (!reply.complete()) throw new InvalidDecisionException("Генерация не завершена");
      if (job.result.isDone() || !Instant.now().isBefore(job.expires)) {
        decisions.reject(id, "Ответ устарел");
        throw new TimeoutException();
      }
      if (k.purpose == Purpose.RESEARCH) decisions.complete(id, "Исследование", "{}");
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
