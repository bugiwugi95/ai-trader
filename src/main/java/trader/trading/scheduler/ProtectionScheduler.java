package trader.trading.scheduler;

import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.market.client.SberMarket;
import trader.trading.service.TradingEngine;
import trader.trading.service.TradingEngine.Extremes;

@Component
public final class ProtectionScheduler {
  private final TradingEngine engine;

  public ProtectionScheduler(TradingEngine engine) {
    this.engine = engine;
  }

  private final java.util.concurrent.atomic.AtomicReference<Extremes> prices =
      new java.util.concurrent.atomic.AtomicReference<>();

  @EventListener
  public void price(SberMarket.Event event) {
    switch (event.type()) {
      case PRICE_UPDATED ->
          prices.updateAndGet(
              old ->
                  new Extremes(
                      old == null || event.price() <= old.low().price() ? event : old.low(),
                      old == null || event.price() >= old.high().price() ? event : old.high()));
      default -> {}
    }
  }

  // Only the fixed-delay task accesses retry. Wait for a new quote after a disconnect.
  private Extremes retry;

  @Scheduled(fixedDelay = 1000)
  public void checkUpdates() {
    var batch = prices.getAndSet(null);
    if (batch == null) return;
    if (retry != null) {
      batch =
          new Extremes(
              batch.low().price() <= retry.low().price() ? batch.low() : retry.low(),
              batch.high().price() >= retry.high().price() ? batch.high() : retry.high());
    }
    retry = batch;
    if (engine.protectPriceBatch(batch)) retry = null;
  }
}
