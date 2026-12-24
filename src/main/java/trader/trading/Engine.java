package trader.trading;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.ai.Advisor;
import trader.config.*;
import trader.config.Options.*;
import trader.market.Quotes;
import trader.portfolio.*;
import trader.portfolio.Ledger.Pending;
import trader.risk.Risk;
import trader.telegram.Notify;

@Component
public class Engine {
  private final Options c;
  private final Ledger ledger;
  private final Risk risk;
  private final Quotes quotes;
  private final Broker broker;
  private final Advisor advisor;
  private final Notify notify;

  public Engine(
      Options c,
      Ledger ledger,
      Risk risk,
      Quotes quotes,
      Broker broker,
      Advisor advisor,
      Notify notify) {
    this.c = c;
    this.ledger = ledger;
    this.risk = risk;
    this.quotes = quotes;
    this.broker = broker;
    this.advisor = advisor;
    this.notify = notify;
  }

  @PostConstruct
  void init() {
    ledger.configure(c);
    for (var m : c.markets())
      for (var mode : c.modes()) ledger.init(c.id(m, mode), m == Market.STOCK ? 100000 : c.usdt());
    if (!c.demo()) {
      Options.secret("TELEGRAM_BOT_TOKEN");
      if (c.markets().contains(Market.STOCK)) Options.secret("TINVEST_SANDBOX_TOKEN");
      if (c.modes().stream().anyMatch(x -> x != Mode.ALGO)) Options.secret("GIGACHAT_AUTH_KEY");
      if (c.stockSandbox()) Options.secret("TINVEST_ACCOUNT_ID");
      if (c.cryptoTestnet()) {
        Options.secret("BYBIT_TESTNET_API_KEY");
        Options.secret("BYBIT_TESTNET_API_SECRET");
      }
    }
  }

  private boolean active() {
    return offline() || ledger.running();
  }

  private boolean offline() {
    return c.demo()
        && (System.getenv("TELEGRAM_BOT_TOKEN") == null
            || System.getenv("TELEGRAM_BOT_TOKEN").isBlank());
  }

  @Scheduled(
      fixedDelayString = "${agent.minutes}",
      timeUnit = java.util.concurrent.TimeUnit.MINUTES)
  public synchronized void cycle() {
    if (!active()) return;
    for (Market market : c.markets()) {
      Quotes.Snapshot snapshot;
      try {
        snapshot = quotes.read(market);
      } catch (Exception e) {
        notify.send(market.symbol() + " — нет свежих данных или ошибка API, сделки пропущены");
        continue;
      }
      for (Mode mode : c.modes()) {
        String id = c.id(market, mode);
        try {
          step(id, market, mode, snapshot);
        } catch (Exception e) {
          notify.send(
              id
                  + " — ошибка анализа, лимит или нет подтверждения заявки. Проверьте /status и"
                  + " /tokens");
        }
      }
    }
  }

  void step(String id, Market market, Mode mode, Quotes.Snapshot snapshot) {
    Book b = ledger.load(id);
    if (ledger.pending(id).isPresent() || b.candle >= snapshot.time() || !active()) return;
    var data = snapshot.data();
    b.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    b.candle = snapshot.time();
    String limit = risk.limit(b);
    Side side = data.side();
    if (!limit.isEmpty()) {
      notify.send(id + " — " + limit);
      side = Side.SELL;
    }
    double qty = risk.size(b, market, side);
    if (qty <= 0) {
      if (side == Side.BUY && b.qty == 0)
        notify.send(id + " — лимита или баланса недостаточно для покупки");
      ledger.save(id, b);
      return;
    }
    if (limit.isEmpty()) {
      try {
        side = advisor.confirm(id, mode, market.symbol(), data);
      } catch (Exception e) {
        ledger.save(id, b);
        throw e;
      }
    }
    if (side == Side.HOLD || !active()) {
      ledger.save(id, b);
      return;
    }
    if (c.external(market, mode) && market == Market.STOCK) broker.checkStock(side, qty, b.mark);
    var order = new Pending(UUID.randomUUID(), side, qty);
    if (!ledger.reserve(id, b, order, offline())) return;
    if (c.external(market, mode)) {
      if (!ledger.running()) {
        ledger.settle(id, b, order, new Book.Fill(0, 0, 0));
        return;
      }
      broker.submit(market, side, qty, order.key());
    } else finish(id, b, order, broker.paper(side, qty, b.mark));
  }

  @Scheduled(fixedDelay = 30000)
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
            broker.lookup(m, order.key()).ifPresent(fill -> finish(id, b, order, fill));
          else finish(id, b, order, broker.paper(order.side(), order.quantity(), b.mark));
        } catch (Exception e) {
          System.err.println(id + " — заявка ожидает сверки");
        }
      }
  }

  private void finish(String id, Book b, Pending order, Book.Fill fill) {
    ledger.settle(id, b, order, fill);
    notify.send(
        id
            + (fill.qty() == 0
                ? " — заявка отменена"
                : (order.side() == Side.BUY ? " — покупка " : " — продажа ")
                    + ("%.8f по %.2f, комиссия %.4f")
                        .formatted(fill.qty(), fill.price(), fill.fee())));
  }
}
