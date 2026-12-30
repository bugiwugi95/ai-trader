package trader.ai.service;

import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;
import trader.ai.client.AiProvider;
import trader.ai.exception.InvalidDecisionException;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

@Service
public final class GigaChatQueue {
  static final int CAPACITY = 16;

  public record Key(String portfolio, Mode mode, Model model, Purpose purpose, UUID snapshot) {}

  public record Answer(long decisionId, AiProvider.Reply reply) {
    public String content() {
      if (!reply.complete())
        throw new InvalidDecisionException("Генерация не завершена");
      return reply.text();
    }
  }

  public static String correction(String prompt, String code) {
    return "Исправь предыдущий ответ (" + code
        + "). Верни один полный JSON по схеме, проверь поля, типы и диапазоны.\n" + prompt;
  }

  record Job(Key key, String prompt, Instant expires, CompletableFuture<Answer> result) {}

  private final TradingProperties properties;
  private final GigaChatRequestExecutor executor;
  private final Deque<Job> trading = new ArrayDeque<>();
  private final Deque<Job> research = new ArrayDeque<>();
  private final Set<Key> keys = new HashSet<>();
  private Thread worker;
  private boolean closed;
  private int tradingStreak, planningStreak;

  public GigaChatQueue(
      AiProvider provider, TradingProperties properties, DecisionRepository decisions) {
    this.properties = properties;
    executor = new GigaChatRequestExecutor(provider, properties, decisions);
  }

  public CompletableFuture<Answer> submit(Key key, String prompt, Instant validUntil) {
    Job dropped = null;
    CompletableFuture<Answer> result;
    synchronized (this) {
      if (properties.demo()
          || closed
          || key.snapshot == null
          || key.purpose == null
          || key.model == null
          || prompt.isBlank()
          || prompt.length() > (key.mode == Mode.MULTI_AGENT ? 12000 : 4096))
        throw new RejectedExecutionException();
      long millis = Math.min(95_000, Duration.between(Instant.now(), validUntil).toMillis());
      if (millis <= 0) throw new RejectedExecutionException("Задача устарела");
      purge(trading);
      purge(research);
      if (keys.contains(key)) throw new RejectedExecutionException("Повторная задача");
      if (trading.size() + research.size() >= CAPACITY) {
        if (key.purpose != Purpose.TRADING || research.isEmpty())
          throw new RejectedExecutionException();
        dropped = research.removeLast();
        keys.remove(dropped.key);
      }
      result = new CompletableFuture<Answer>().orTimeout(millis, TimeUnit.MILLISECONDS);
      keys.add(key);
      var job = new Job(key, prompt, validUntil, result);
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
      for (var it = trading.iterator(); it.hasNext(); ) {
        var job = it.next();
        var key = job.key;
        if (key.mode == Mode.MULTI_AGENT && key.model == Model.MAX) {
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
        boolean serveResearch = !research.isEmpty() && (trading.isEmpty() || tradingStreak >= 4);
        job = serveResearch ? research.poll() : nextTrade();
        tradingStreak = serveResearch || job == null ? 0 : Math.min(4, tradingStreak + 1);
        if (job == null) {
          worker = null;
          return;
        }
      }
      Answer answer;
      try {
        try {
          if (job.result.isDone()) continue;
          if (!Instant.now().isBefore(job.expires)) throw new TimeoutException();
          answer = executor.request(job);
          if (!Instant.now().isBefore(job.expires)) throw new TimeoutException();
        } finally {
          // A completion callback can immediately submit the same key.
          synchronized (this) {
            keys.remove(job.key);
          }
        }
        job.result.complete(answer);
      } catch (Exception e) {
        job.result.completeExceptionally(e);
      }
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
