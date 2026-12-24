package trader.trading;

import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import trader.broker.*;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.portfolio.*;
import trader.portfolio.PortfolioRepository.PendingOrder;

@Service
public record OrderService(
    TradingProperties properties,
    PortfolioRepository portfolios,
    TradingNotifier notifier,
    List<Broker> brokers,
    PaperTradingService paperTrading) {
  private Broker broker(Market market) {
    return brokers.stream().filter(broker -> broker.market() == market).findFirst().orElseThrow();
  }

  void execute(
      String id,
      Portfolio portfolio,
      Market market,
      Mode mode,
      Side side,
      double qty,
      boolean offline) {
    if (properties.external(market, mode)) broker(market).check(side, qty, portfolio.mark());
    var order = new PendingOrder(UUID.randomUUID(), side, qty);
    if (!portfolios.reserve(id, portfolio, order, offline)) return;
    if (properties.external(market, mode)) {
      if (!portfolios.running()) {
        portfolios.settle(id, portfolio, order, new Portfolio.OrderFill(0, 0, 0));
        return;
      }
      broker(market).submit(side, qty, order.key());
    } else finish(id, portfolio, order, paperTrading.execute(side, qty, portfolio.mark()));
  }

  public synchronized void reconcile() {
    for (var m : properties.markets())
      for (var mode : properties.modes()) {
        String id = properties.id(m, mode);
        try {
          var pending = portfolios.pending(id);
          if (pending.isEmpty()) continue;
          var order = pending.get();
          Portfolio portfolio = portfolios.load(id);
          if (properties.external(m, mode))
            broker(m).lookup(order.key()).ifPresent(fill -> finish(id, portfolio, order, fill));
          else
            finish(
                id,
                portfolio,
                order,
                paperTrading.execute(order.side(), order.quantity(), portfolio.mark()));
        } catch (Exception e) {
          LoggerFactory.getLogger(OrderService.class)
              .warn("{} — заявка ожидает сверки ({})", id, e.getClass().getSimpleName());
        }
      }
  }

  private void finish(
      String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    portfolios.settle(id, portfolio, order, fill);
    notifier.orderSettled(id, order.side(), fill);
  }
}
