package trader.trading.scheduler;

import java.time.*;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import trader.market.client.SberMarket;
import trader.trading.dto.CycleReport;
import trader.trading.event.TradingNotifier;
import trader.trading.repository.CycleRepository;
import trader.trading.service.TradingEngine;

@Service
public class TradingScheduler {
  private static final Logger log = LoggerFactory.getLogger(TradingScheduler.class);
  private final TradingEngine engine;
  private final TaskScheduler scheduler;
  private final CycleRepository history;
  private final TradingNotifier notifier;
  private final Duration delay;
  private ScheduledFuture<?> scheduled;
  private long generation;
  private boolean enabled;
  private boolean pendingEvent;
  private boolean recovering = true;
  private Instant lastClose = Instant.EPOCH;
  private volatile boolean busy;
  private volatile Instant next;
  private volatile String failure;

  public TradingScheduler(
      TradingEngine engine,
      TaskScheduler scheduler,
      CycleRepository history,
      TradingNotifier notifier,
      @Value("${agent.minutes}") int minutes) {
    this.engine = engine;
    this.scheduler = scheduler;
    this.history = history;
    this.notifier = notifier;
    delay = Duration.ofMinutes(minutes);
  }

  @EventListener(ApplicationReadyEvent.class)
  void resume() {
    if (engine.active()) start();
  }

  @EventListener
  synchronized void marketEvent(SberMarket.Event event) {
    if (!enabled) return;
    switch (event.type()) {
      case DATA_STALE, CONNECTION_LOST, MARKET_STATUS_CHANGED -> {
        recovering = true;
        return;
      }
      case PRICE_UPDATED -> {
        if (!recovering) return;
        recovering = false;
      }
      case CANDLE_CLOSED -> {
        if (event.frame() != SberMarket.Frame.M15 || !event.at().isAfter(lastClose)) return;
        lastClose = event.at();
      }
      default -> {
        return;
      }
    }
    if (busy) pendingEvent = true;
    else schedule(Instant.now());
  }

  public synchronized void start() {
    enabled = true;
    if (!busy) schedule(Instant.now());
  }

  public synchronized void stop() {
    enabled = false;
    pendingEvent = false;
    recovering = true;
    generation++;
    if (scheduled != null) scheduled.cancel(false);
    next = null;
  }

  private void schedule(Instant time) {
    if (scheduled != null) scheduled.cancel(false);
    long ticket = ++generation;
    next = time;
    scheduled = scheduler.schedule(() -> run(ticket), time);
  }

  private void run(long ticket) {
    synchronized (this) {
      if (ticket != generation || busy || !enabled) return;
      busy = true;
      scheduled = null;
      next = null;
    }
    boolean eventDriven = engine.eventDriven();
    Instant started = Instant.now();
    failure = null;
    log.info("event=cycle_started at={}", started);
    try {
      var results = engine.analyze();
      for (var result : results) {
        log.info(
            "event=strategy_result at={} portfolio=\"{}\" candle={} signal={} decision={}"
                + " outcome=\"{}\" error={}",
            started,
            result.portfolio(),
            result.candle(),
            result.indicators() == null ? null : result.indicators().side(),
            result.decision(),
            result.outcome(),
            result.error());
      }
      synchronized (this) {
        if (enabled && !eventDriven) next = Instant.now().plus(delay);
      }
      var report =
          new CycleReport(
              started, next, results, results.stream().anyMatch(CycleReport.Result::error));
      boolean repeat = (report.hasErrors() || !report.waitingReason().isEmpty())
          && history.latest().map(previous -> sameProblem(report, previous)).orElse(false);
      history.save(report);
      if (report.hasErrors()) failure = "Ошибки анализа или исполнения";
      if (!repeat && (report.hasErrors() || history.notificationsEnabled())) sendSummary(report);
    } catch (RuntimeException e) {
      failure = e.getClass().getSimpleName();
      log.error("event=cycle_failed at={} error={}", started, failure);
      notifier.critical("Алгоритм");
    } finally {
      synchronized (this) {
        busy = false;
        if (enabled && pendingEvent) {
          pendingEvent = false;
          schedule(Instant.now());
        } else if (enabled && !eventDriven)
          schedule(next == null ? Instant.now().plus(delay) : next);
        log.info(
            "event=cycle_finished at={} duration_ms={} next={} error={}",
            started,
            Duration.between(started, Instant.now()).toMillis(),
            next,
            failure);
      }
    }
  }

  private static boolean sameProblem(CycleReport report, CycleReport previous) {
    if (!report.hasErrors()) return report.waitingReason().equals(previous.waitingReason());
    if (!previous.hasErrors() || report.results().stream()
        .anyMatch(r -> r.outcome().startsWith("Исполнено "))) return false;
    return problems(report).equals(problems(previous));
  }

  private static List<List<String>> problems(CycleReport report) {
    return report.results().stream().filter(CycleReport.Result::error)
        .map(r -> List.of(r.portfolio(), r.rationale(), r.outcome())).toList();
  }

  private void sendSummary(CycleReport report) {
    try {
      notifier.cycleCompleted(report);
    } catch (RuntimeException e) {
      failure = report.hasErrors() ? "Ошибка анализа и отправки сводки" : "Ошибка отправки сводки";
      log.warn(
          "event=summary_failed at={} error={}", report.startedAt(), e.getClass().getSimpleName());
    }
  }

  public Instant next() {
    return next;
  }

  public boolean busy() {
    return busy;
  }

  public String failure() {
    return failure;
  }
}
