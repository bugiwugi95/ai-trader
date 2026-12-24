package trader.trading;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.ai.Advisor;
import trader.broker.*;
import trader.config.*;
import trader.config.Options.*;
import trader.market.Quotes;
import trader.portfolio.*;
import trader.risk.Risk;
import trader.telegram.Notify;

@Component
public class Engine {
  private final Options c;
  private final Ledger ledger;
  private final Risk risk;
  private final Quotes quotes;
  private final OrderService orders;
  private final Advisor advisor;
  private final Notify notify;

  public Engine(
      Options c,
      Ledger ledger,
      Risk risk,
      Quotes quotes,
      OrderService orders,
      Advisor advisor,
      Notify notify) {
    this.c = c;
    this.ledger = ledger;
    this.risk = risk;
    this.quotes = quotes;
    this.orders = orders;
    this.advisor = advisor;
    this.notify = notify;
  }

  @PostConstruct
  void init() {
    ledger.configure(c);
    for (var m : c.markets())
      for (var mode : c.modes()) ledger.init(c.id(m, mode), m == Market.STOCK ? 100000 : c.usdt());
    if (!c.demo()) Options.secret("TELEGRAM_BOT_TOKEN");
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
        LoggerFactory.getLogger(Engine.class)
            .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
        notify.send(market.symbol() + " — нет свежих данных или ошибка API, сделки пропущены");
        continue;
      }
      for (Mode mode : c.modes()) {
        String id = c.id(market, mode);
        try {
          step(id, market, mode, snapshot);
        } catch (Exception e) {
          LoggerFactory.getLogger(Engine.class)
              .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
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
    if (ledger.pending(id).isPresent() || b.candle() >= snapshot.time() || !active()) return;
    var data = snapshot.data();
    b.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    b.recordCandle(snapshot.time());
    String limit = risk.limit(b);
    Side side = data.side();
    if (!limit.isEmpty()) {
      notify.send(id + " — " + limit);
      side = Side.SELL;
    }
    double qty = risk.size(b, market, side);
    if (qty <= 0) {
      if (side == Side.BUY && b.qty().signum() == 0)
        notify.send(id + " — лимита или баланса недостаточно для покупки");
      ledger.save(id, b);
      return;
    }
    if (limit.isEmpty()) {
      try {
        side = advisor.confirm(id, mode, market.symbol(), data);
      } catch (Exception e) {
        LoggerFactory.getLogger(Engine.class)
            .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
        ledger.save(id, b);
        throw e;
      }
    }
    if (side == Side.HOLD || !active()) {
      ledger.save(id, b);
      return;
    }
    orders.execute(id, b, market, mode, side, qty, offline());
  }

  @Scheduled(fixedDelay = 30000)
  public synchronized void reconcile() {
    orders.reconcile();
  }
}
