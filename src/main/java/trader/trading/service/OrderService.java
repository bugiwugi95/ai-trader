package trader.trading.service;

import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import trader.broker.client.Broker;
import trader.broker.service.PaperTradingService;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.service.MarketDataService;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.PortfolioRepository;
import trader.portfolio.repository.PortfolioRepository.PendingOrder;
import trader.trading.event.TradingNotifier;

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

  String execute(
      String id,
      Portfolio portfolio,
      Market market,
      Mode mode,
      Side side,
      double qty,
      boolean allowWhileStopped,
      String reason,
      MarketDataService.MarketSnapshot snapshot,
      java.time.Instant deadline) {
    if (mode == Mode.MULTI_AGENT) throw new IllegalStateException("Режим ещё не активен");
    if (properties.external(market, mode)) broker(market).check(side, qty, portfolio.mark());
    // Retries of one snapshot reuse the intent. Different snapshots may share a candle.
    var intent =
        UUID.nameUUIDFromBytes(
            (id + "|" + snapshot.id() + "|" + side)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var order =
        new PendingOrder(
            intent,
            side,
            qty,
            snapshot.id(),
            snapshot.data() == null ? null : java.math.BigDecimal.valueOf(snapshot.data().price()),
            deadline);
    if (!portfolios.reserve(id, portfolio, order, allowWhileStopped))
      return "Остановка или заявка уже зарегистрирована";
    if (properties.external(market, mode)) {
      if (!portfolios.running()) {
        portfolios.settle(id, portfolio, order, new Portfolio.OrderFill(0, 0, 0));
        return "Остановлено до отправки";
      }
      broker(market).submit(side, qty, order.key());
      return "Отправлено на сверку";
    }
    var fill = paperTrading.execute(side, qty, portfolio.mark());
    finish(id, portfolio, order, fill, reason, true);
    return "Исполнено %s %.8f по %.2f, комиссия %.4f"
        .formatted(side, fill.qty(), fill.price(), fill.fee());
  }

  public synchronized void reconcile() {
    for (var m : properties.markets())
      for (var account : properties.maintenanceIds(m).entrySet()) {
        var mode = account.getValue();
        String id = account.getKey();
        try {
          reconcile(id, m, mode);
        } catch (Exception e) {
          LoggerFactory.getLogger(OrderService.class)
              .warn("{} — заявка ожидает сверки ({})", id, e.getClass().getSimpleName());
        }
      }
  }

  private void reconcile(String id, Market market, Mode mode) {
    var pending = portfolios.pending(id);
    if (pending.isEmpty()) return;
    var order = pending.get();
    Portfolio portfolio = portfolios.load(id);
    if (properties.external(market, mode))
      broker(market)
          .lookup(order.key())
          .ifPresent(fill -> finish(id, portfolio, order, fill, RECONCILED, false));
    else if (!java.time.Instant.now().isBefore(order.deadline())
        || order.side() == Side.BUY
            && (!properties.modes().contains(mode) || !id.equals(properties.id(market, mode))))
      finish(
          id,
          portfolio,
          order,
          new Portfolio.OrderFill(0, 0, 0),
          "Истёк срок или сменился экземпляр. Заявка отменена",
          false);
    else
      finish(
          id,
          portfolio,
          order,
          paperTrading.execute(order.side(), order.quantity(), portfolio.mark()),
          RECONCILED,
          true);
  }

  private static final String RECONCILED = "Сверка ранее созданной заявки";

  private void finish(
      String id,
      Portfolio portfolio,
      PendingOrder order,
      Portfolio.OrderFill fill,
      String reason,
      boolean paperFill) {
    var profit =
        order.side() == Side.SELL && fill.qty() > 0
            ? fill.price()
                .subtract(portfolio.entry())
                .multiply(java.math.BigDecimal.valueOf(fill.qty()))
                .subtract(fill.fee())
            : null;
    if (paperFill) portfolios.settlePaper(id, portfolio, order, fill);
    else portfolios.settle(id, portfolio, order, fill);
    try {
      notifier.orderSettled(
          new TradingNotifier.Receipt(id, order.side(), fill, portfolio.cash(), profit, reason));
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(OrderService.class)
          .warn(
              "event=trade_notification_failed portfolio={} error={}",
              id,
              e.getClass().getSimpleName());
    }
  }
}
