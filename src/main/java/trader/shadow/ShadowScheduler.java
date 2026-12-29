package trader.shadow;

import java.time.*;
import java.util.concurrent.atomic.*;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.config.TradingProperties.*;
import trader.market.*;
import trader.shadow.TradingPlan.State;

@Component
final class ShadowScheduler {
  private final Agents agents;
  private final ShadowBook book;
  private final SberHistory history;
  private final boolean enabled;
  private final AtomicReference<String> event = new AtomicReference<>("START");
  private final AtomicBoolean revise = new AtomicBoolean();
  private final AtomicBoolean observing = new AtomicBoolean(), planning = new AtomicBoolean(),
      researching = new AtomicBoolean();
  private long generation = Long.MIN_VALUE;
  private Instant nextObservation = Instant.EPOCH;
  private Instant control = Instant.EPOCH, nextPlan = Instant.EPOCH, nextResearch = Instant.EPOCH;

  ShadowScheduler(Agents agents, ShadowBook book, SberHistory history) {
    this.agents = agents;
    this.book = book;
    this.history = history;
    var settings = book.settings();
    enabled = !settings.demo() && settings.modes().contains(Mode.MULTI_AGENT)
        && settings.markets().contains(Market.STOCK);
  }

  @EventListener
  void accept(SberMarket.Event e) {
    if (!enabled) return;
    switch (e.type()) {
      case REGIME_CHANGED, VOLUME_SPIKE, VOLATILITY_CHANGED, MARKET_STATUS_CHANGED,
          DATA_STALE, CONNECTION_LOST -> {
        event.set(e.type()+"_"+e.frame());
        revise.set(true);
      }
      case CANDLE_CLOSED -> event.compareAndSet(null,"CLOSE_"+e.frame());
      default -> {}
    }
  }

  @FunctionalInterface
  interface Task { void run() throws Exception; }

  private void launch(AtomicBoolean busy, Task work) {
    if (!busy.compareAndSet(false,true)) return;
    Thread.ofVirtual().start(() -> {
      try {
        work.run();
      } catch (Exception e) {
        org.slf4j.LoggerFactory.getLogger(getClass()).warn("event=shadow_skipped cause={}",e.getClass().getSimpleName());
      } finally {
        busy.set(false);
      }
    });
  }

  @Scheduled(fixedDelay=1000)
  void poll() {
    if (!enabled || !book.portfolios().ownsEngine()) return;
    boolean running = book.portfolios().running();
    if (!running && generation==-1) return;
    if (!running || generation!=book.memory().generation()) {
      book.recover();
      generation = running ? book.memory().generation() : -1;
      if (!running) return;
    }
    var now = Instant.now();
    var live = book.live();
    boolean change = revise.getAndSet(false);
    if (live.isPresent()) {
      var row = live.get();
      try {
        if (change && row.state()!=State.TRIGGERED) book.end(row.plan(),State.INVALIDATED,"RECONSIDER");
        else book.tick(row,now);
      } catch (RuntimeException unavailable) {
        book.end(row.plan(),State.INVALIDATED,"DATA_OR_RISK");
      }
    }
    try {
      book.market().view(now);
    } catch (IllegalStateException unavailable) {
      return;
    }
    if (change) nextPlan = now;
    if (!now.isBefore(nextPlan) && !planning.get() && (live.isEmpty() || book.live().isEmpty())) {
      nextPlan = now.plusSeconds(180);
      launch(planning,() -> book.propose(book.snapshot("PLAN"),agents));
    }
    if ((event.get()!=null || !now.isBefore(control)) && !observing.get() && !now.isBefore(nextObservation)) {
      nextObservation = now.plusSeconds(30);
      var trigger = event.getAndSet(null);
      control = now.plusSeconds(300);
      launch(observing,() -> {
        var observation = agents.observe(book.snapshot(trigger==null ? "CONTROL" : trigger));
        if (observation.reconsider() || observation.change()==Agents.Change.REVERSAL) revise.set(true);
      });
    }
    if (!now.isBefore(nextResearch) && !researching.get()) {
      nextResearch = now.plusSeconds(3600);
      launch(researching,() -> {
        var s = book.snapshot("HOURLY");
        var frame = now.atZone(ZoneId.of("Europe/Moscow")).getHour()>=21
            ? SberMarket.Frame.M5 : SberMarket.Frame.M1;
        trader.research.Backtester.Dataset data;
        try {
          data = history.load(now,frame);
        } catch (java.io.IOException | IllegalArgumentException unavailable) {
          book.memory().begin(s,AgentRole.RESEARCHER,Model.PRO,java.util.Map.of(),now.plusSeconds(3600));
          book.memory().finish(s,AgentRole.RESEARCHER,null,"NO_HISTORY");
          return;
        }
        agents.research(s,data);
      });
    }
  }
}
