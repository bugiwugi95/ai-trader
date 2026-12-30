package trader.shadow.scheduler;

import java.time.*;
import java.util.concurrent.atomic.*;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.market.service.SberHistory;
import trader.research.service.Backtester;
import trader.shadow.model.TradingPlan.State;
import trader.shadow.repository.ShadowPlanRepository.Live;
import trader.shadow.service.Agents;
import trader.shadow.service.ShadowBook;

@Component
public final class ShadowScheduler {
  private final Agents agents;
  private final ShadowBook book;
  private final SberHistory history;
  private final boolean enabled;
  private final boolean stock;
  private final AtomicReference<String> event = new AtomicReference<>("START");
  private final AtomicReference<ShadowBook.Extremes> extremes = new AtomicReference<>();
  private final AtomicBoolean revise = new AtomicBoolean();
  private final AtomicBoolean observing = new AtomicBoolean(),
      analyzing = new AtomicBoolean(),
      planning = new AtomicBoolean(),
      researching = new AtomicBoolean();
  private long generation = Long.MIN_VALUE;
  private final AtomicBoolean fetching = new AtomicBoolean();
  private Instant nextDataLog = Instant.EPOCH;
  private Instant nextNews = Instant.EPOCH;
  private Instant lastPlan = Instant.EPOCH;
  private Instant nextAnalysis = Instant.EPOCH;
  private Instant nextObservation = Instant.EPOCH;
  private Instant control = Instant.EPOCH, nextPlan = Instant.EPOCH, nextResearch = Instant.EPOCH;

  public ShadowScheduler(Agents agents, ShadowBook book, SberHistory history) {
    this.agents = agents;
    this.book = book;
    this.history = history;
    var settings = book.settings();
    stock = !settings.demo() && settings.markets().contains(Market.STOCK);
    enabled = stock && settings.modes().contains(Mode.MULTI_AGENT);
  }

  @EventListener
  public void accept(SberMarket.Event e) {
    if (!stock) return;
    switch (e.type()) {
      case PRICE_UPDATED ->
          extremes.updateAndGet(r -> r == null ? new ShadowBook.Extremes(e, e) : r.add(e));
      case REGIME_CHANGED,
          VOLUME_SPIKE,
          VOLATILITY_CHANGED,
          MARKET_STATUS_CHANGED,
          DATA_STALE,
          CONNECTION_LOST -> {
        event.set(e.type() + "_" + e.frame());
        revise.set(true);
      }
      case CANDLE_CLOSED -> event.compareAndSet(null, "CLOSE_" + e.frame());
      default -> {}
    }
  }

  @FunctionalInterface
  interface Task {
    void run() throws Exception;
  }

  private void launch(AtomicBoolean busy, Task work) {
    if (!busy.compareAndSet(false, true)) return;
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                work.run();
              } catch (Exception e) {
                org.slf4j.LoggerFactory.getLogger(getClass())
                    .warn("event=shadow_skipped cause={}", e.getClass().getSimpleName());
                if (busy == planning && book.notifier() != null && book.portfolios().shadowRunning()
                    && !(e instanceof java.util.concurrent.CancellationException)
                    && !(e instanceof IllegalStateException))
                  book.notifier().critical("ИИ");
              } finally {
                busy.set(false);
              }
            });
  }

  @Scheduled(fixedDelay = 1000)
  public void poll() {
    if (!stock || !book.portfolios().ownsEngine()) return;
    var now = Instant.now();
    boolean running = enabled && book.portfolios().shadowRunning();
    if (!running && generation != -1 || running && generation != book.memory().generation()) {
      book.plans().recover(book.paperMode());
      generation = running ? book.memory().generation() : -1;
    }
    if (!running && book.portfolios().halted()) {
      extremes.set(null);
      return;
    }
    if (running) {
      scheduleResearch(now);
      if (!now.isBefore(nextNews)) {
        nextNews = now.plusSeconds(600);
        launch(fetching, agents.news()::refresh);
      }
    }
    // Separate ticks arriving during I/O. Restore the batch on any failed protection attempt.
    var range = extremes.getAndSet(null);
    boolean processed = false;
    boolean change;
    java.util.Optional<Live> live;
    try {
      boolean protectedExit = book.protect(now, range);
      if (!running) {
        processed = true;
        return;
      }
      live = book.plans().live();
      change = revise.getAndSet(false) || protectedExit;
      if (live.isPresent()) {
        var row = live.get();
        try {
          // Market signals can bring the next decision forward. Data gaps are checked in tick.
          if (protectedExit && row.state() != State.TRIGGERED)
            book.plans().end(row.plan(), State.INVALIDATED, "RECONSIDER");
          else book.tick(row, now, range);
        } catch (RuntimeException unavailable) {
          if (row.state() == State.TRIGGERED) return;
          book.plans().end(row.plan(), State.INVALIDATED, "DATA_OR_RISK");
        }
      }
      processed = true;
    } catch (IllegalStateException unavailable) {
      return;
    } finally {
      if (!processed && range != null)
        extremes.updateAndGet(
            next -> next == null ? range : next.add(range.low()).add(range.high()));
    }
    try {
      book.market().view(now);
    } catch (IllegalStateException unavailable) {
      if (!now.isBefore(nextDataLog)) {
        nextDataLog = now.plusSeconds(180);
        org.slf4j.LoggerFactory.getLogger(getClass()).info(
            "event=max_skipped reason=MARKET_OR_FRAMES_UNAVAILABLE");
      }
      return;
    }
    schedulePlan(now, change, live);
    if (!now.isBefore(nextAnalysis) && !analyzing.get()) {
      nextAnalysis = now.plusSeconds(180);
      launch(analyzing, () -> agents.analyze(book.snapshot("CHART")));
    }
    scheduleObservation(now);
  }

  private void schedulePlan(Instant now, boolean change, java.util.Optional<Live> live) {
    if (change) nextPlan = lastPlan.plusSeconds(60);
    if (!now.isBefore(nextPlan)
        && !planning.get()
        && (live.isEmpty() || book.plans().live().isEmpty())) {
      lastPlan = now;
      nextPlan = now.plusSeconds(180);
      launch(planning, () -> book.propose(book.snapshot("PLAN"), agents));
    }
  }

  private void scheduleObservation(Instant now) {
    if ((event.get() != null || !now.isBefore(control))
        && !observing.get()
        && !now.isBefore(nextObservation)) {
      var trigger = event.getAndSet(null);
      nextObservation = now.plusSeconds(trigger != null && trigger.startsWith("CLOSE_") ? 60 : 30);
      control = now.plusSeconds(300);
      launch(
          observing,
          () -> agents.observe(book.snapshot(trigger == null ? "CONTROL" : trigger)));
    }
  }

  private void scheduleResearch(Instant now) {
    if (!now.isBefore(nextResearch) && !researching.get()) {
      nextResearch = now.plusSeconds(3600);
      launch(
          researching,
          () -> {
            book.memory().compact();
            if (book.paperMode()) {
              try {
                agents.reviewTrades(book.portfolio());
              } catch (Exception failure) {
                if (Thread.currentThread().isInterrupted()) return;
                org.slf4j.LoggerFactory.getLogger(ShadowScheduler.class).warn("event=experience_failed");
              }
            }
            if (agents.resumeResearch()) return;
            var frame = SberMarket.Frame.values()[Math.floorMod(now.getEpochSecond() / 3600, 4)];
            Backtester.Dataset data;
            try {
              data = book.paperMode() ? history.researchWindow(now, frame) : history.load(now, frame);
            } catch (java.io.IOException | IllegalArgumentException unavailable) {
              var s = book.researchSnapshot();
              book.memory()
                  .begin(
                      s,
                      AgentRole.RESEARCHER,
                      Model.PRO,
                      java.util.Map.of(),
                      now.plusSeconds(3600));
              String reason = switch (String.valueOf(unavailable.getMessage())) {
                case "HISTORY_GAP", "HISTORY_SHORT", "HISTORY_SOURCE" -> unavailable.getMessage();
                default -> "NO_HISTORY";
              };
              book.memory().finish(s, AgentRole.RESEARCHER, null, reason);
              return;
            }
            org.slf4j.LoggerFactory.getLogger(ShadowScheduler.class).info(
                "event=history_ready frame={} bars={} official={}",
                data.frame(), data.bars().size(), "TINVEST:SBER".equals(data.source()));
            agents.research(book.researchSnapshot(), data);
          });
    }
  }
}
