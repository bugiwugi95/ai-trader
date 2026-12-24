package trader.trading;

import java.time.*;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import trader.broker.*;
import trader.config.*;
import trader.config.Options.*;
import trader.portfolio.*;
import trader.portfolio.Ledger.Pending;
import trader.telegram.Notify;

@Component
public record OrderService(
    Options c, Ledger ledger, Notify notifyService, List<Broker> brokers, PaperBroker paper) {
  private Broker broker(Market market) {
    return brokers.stream().filter(b -> b.market() == market).findFirst().orElseThrow();
  }

  void execute(
      String id, Book b, Market market, Mode mode, Side side, double qty, boolean offline) {
    if (c.external(market, mode)) broker(market).check(side, qty, b.mark());
    var order = new Pending(UUID.randomUUID(), side, qty);
    if (!ledger.reserve(id, b, order, offline)) return;
    if (c.external(market, mode)) {
      if (!ledger.running()) {
        ledger.settle(id, b, order, new Book.Fill(0, 0, 0));
        return;
      }
      broker(market).submit(side, qty, order.key());
    } else finish(id, b, order, paper.paper(side, qty, b.mark()));
  }

  public synchronized void reconcile() {
    for (var m : c.markets())
      for (var mode : c.modes()) {
        String id = c.id(m, mode);
        try {
          var pending = ledger.pending(id);
          if (pending.isEmpty()) continue;
          var order = pending.get();
          Book b = ledger.load(id);
          if (c.external(m, mode))
            broker(m).lookup(order.key()).ifPresent(fill -> finish(id, b, order, fill));
          else finish(id, b, order, paper.paper(order.side(), order.quantity(), b.mark()));
        } catch (Exception e) {
          LoggerFactory.getLogger(OrderService.class)
              .warn("{} — заявка ожидает сверки ({})", id, e.getClass().getSimpleName());
        }
      }
  }

  private void finish(String id, Book b, Pending order, Book.Fill fill) {
    ledger.settle(id, b, order, fill);
    notifyService.send(
        id
            + (fill.qty() == 0
                ? " — заявка отменена"
                : (order.side() == Side.BUY ? " — покупка " : " — продажа ")
                    + ("%.8f по %.2f, комиссия %.4f")
                        .formatted(fill.qty(), fill.price(), fill.fee())));
  }
}
