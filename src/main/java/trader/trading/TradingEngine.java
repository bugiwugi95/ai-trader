package trader.trading;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import trader.ai.AiDecisionService;
import trader.ai.InvalidDecisionException;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.SberMarket;
import trader.market.MarketDataService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import trader.market.MarketDataService.MarketSnapshot;
import trader.portfolio.*;
import trader.risk.RiskService;
import trader.trading.CycleReport.*;
import trader.trading.repository.CycleRepository;

@Service
public class TradingEngine {
  private final ApplicationEventPublisher events;
  private final java.util.concurrent.atomic.AtomicBoolean priceChanged =
      new java.util.concurrent.atomic.AtomicBoolean();
  private final TradingProperties properties;
  private final PortfolioRepository portfolios;
  private final RiskService risk;
  private final MarketDataService marketData;
  private final OrderService orders;
  private final AiDecisionService advisor;
  private final CycleRepository history;

  public TradingEngine(
      TradingProperties properties,
      PortfolioRepository portfolios,
      RiskService risk,
      MarketDataService marketData,
      OrderService orders,
      AiDecisionService advisor,
      CycleRepository history, ApplicationEventPublisher events) {
    this.events = events;
    this.properties = properties;
    this.portfolios = portfolios;
    this.risk = risk;
    this.marketData = marketData;
    this.orders = orders;
    this.advisor = advisor;
    this.history = history;
  }

  private static final Logger log = LoggerFactory.getLogger(TradingEngine.class);

  @PostConstruct
  void init() {
    portfolios.configure(properties);
    for (var market : properties.markets())
      for (var mode : properties.modes())
        portfolios.init(
            properties.id(market, mode), market == Market.STOCK ? 100000 : properties.usdt(), mode);
  }

  boolean eventDriven() {
    return !properties.demo() && properties.markets().equals(Set.of(Market.STOCK));
  }

  public boolean active() {
    return portfolios.ownsEngine() && (properties.offlineDemo() || portfolios.running());
  }

  synchronized List<Result> analyze() {
    if (!active()) throw new IllegalStateException("Движок остановлен");
    var results = new ArrayList<Result>();
    for (var market : properties.markets()) {
      MarketSnapshot snapshot = null;
      try {
        snapshot = marketData.read(market);
        var data = snapshot.data();
        if (data != null)
          log.info(
              "event=technical_analysis market={} candle={} price={} rsi={} ema_fast={} ema_slow={}"
                  + " macd={} signal_line={} side={}",
              market,
              snapshot.time(),
              data.price(),
              data.rsi(),
              data.fast(),
              data.slow(),
              data.macd(),
              data.signal(),
              data.side());
      } catch (RuntimeException e) {
        log.warn("event=quotes_failed market={} error={}", market, e.getClass().getSimpleName());
      }
      for (var mode : properties.modes()) {
        String id = properties.id(market, mode);
        try {
          results.add(step(id, market, mode, snapshot));
        } catch (RuntimeException e) {
          log.warn(
              "event=strategy_failed portfolio=\"{}\" error={}", id, e.getClass().getSimpleName());
          results.add(
              new Result(
                  id,
                  market.symbol(),
                  market.currency(),
                  snapshot == null ? null : snapshot.time(),
                  snapshot == null ? null : snapshot.data(),
                  null,
                  "Ошибка обработки",
                  "Проверьте состояние заявок",
                  null,
                  true));
        }
      }
    }
    return List.copyOf(results);
  }

  Result step(String id, Market market, Mode mode, MarketSnapshot snapshot) {
    Portfolio portfolio = portfolios.load(id);
    if (snapshot == null)
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          null,
          null,
          null,
          "Нет свежих котировок",
          "Анализ невозможен",
          Balance.of(portfolio),
          true);
    if (snapshot.data() == null)
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          null,
          null,
          null,
          "Нет свежих котировок",
          snapshot.closed() ? "Рынок закрыт" : "Нет новой свечи",
          Balance.of(portfolio),
          false);
    var data = snapshot.data();
    if (mode == Mode.MULTI_AGENT)
      return new Result(id, market.symbol(), market.currency(), snapshot.time(), data, Side.HOLD,
          "Режим ещё не активен", "Ожидание", Balance.of(portfolio), false);
    if (portfolio.candle() > snapshot.time()) {
      return previousResult(id, market, snapshot, portfolio);
    }
    if (portfolio.candle() == snapshot.time()) {
      if (portfolio.positionSide() == PositionSide.LONG && portfolios.pending(id).isEmpty()) {
        var protection = protect(id, market, mode, portfolio, snapshot);
        if (protection != null) return protection;
      }
      return previousResult(id, market, snapshot, portfolio);
    }
    Instant expires = snapshot.expires(properties.demo());
    if (!Instant.now().isBefore(expires))
      return new Result(id, market.symbol(), market.currency(), snapshot.time(), data,
          Side.HOLD, "Снимок устарел", "Ожидание", Balance.of(portfolio), true);
    portfolio.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));

    boolean pending = portfolios.pending(id).isPresent();
    if (pending)
      return new Result(id, market.symbol(), market.currency(), snapshot.time(), data, null,
          "Заявка на сверке", "Заявка на сверке", Balance.of(portfolio), false);
    portfolio.recordCandle(snapshot.time());
    portfolios.claim(id, portfolio, properties.offlineDemo());
    String limit = risk.limit(portfolio);
    AiDecisionService.Assessment decision;
    try {
      decision =
          limit.isEmpty()
              ? advisor.assess(id, mode, market.symbol(), snapshot, portfolio,
                  risk.size(portfolio, market, Side.BUY))
              : new AiDecisionService.Assessment(Side.SELL, limit);
    } catch (RuntimeException e) {
      log.warn(
          "event=assessment_failed portfolio=\"{}\" error={}", id, e.getClass().getSimpleName());
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          snapshot.time(),
          data,
          null,
          e instanceof AiDecisionService.TokenLimitException
              ? "Лимит токенов"
              : e instanceof InvalidDecisionException
                  ? "Некорректный ответ ИИ: " + e.getMessage()
                  : "Ошибка API GigaChat",
          "Нет решения ИИ",
          Balance.of(portfolio),
          true);
    }
    if (decision.side() == Side.HOLD)
      return executeDecision(id, market, mode, snapshot, portfolio, decision, snapshot.captured());
    var quote = marketData.quote(market, snapshot);
    Instant deadline = quote.expires();
    portfolio.update(quote.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    String protection = risk.limit(portfolio);
    if (!protection.isEmpty())
      decision = new AiDecisionService.Assessment(Side.SELL, protection);
    else {
      if (!limit.isEmpty()) decision = new AiDecisionService.Assessment(Side.HOLD, "Лимит снят");
      if (expires.isBefore(deadline)) deadline = expires;
      if (!Instant.now().isBefore(deadline))
        return new Result(id, market.symbol(), market.currency(), snapshot.time(), data,
            Side.HOLD, "Решение устарело", "Ожидание", Balance.of(portfolios.load(id)), true);
    }
    return executeDecision(id, market, mode, snapshot, portfolio, decision, deadline);
  }

  private Result previousResult(
      String id, Market market, MarketSnapshot snapshot, Portfolio portfolio) {
    var data = snapshot.data();
    var previous =
        history.latest().stream()
            .flatMap(report -> report.results().stream())
            .filter(
                result ->
                    result.portfolio().equals(id)
                        && Objects.equals(result.candle(), snapshot.time()))
            .findFirst();
    return new Result(
        id,
        market.symbol(),
        market.currency(),
        snapshot.time(),
        data,
        previous.map(Result::decision).orElse(null),
        previous.map(Result::rationale).orElse("Нет новой свечи"),
        "Свеча уже обработана",
        Balance.of(portfolio),
        false);
  }

  private Result executeDecision(
      String id,
      Market market,
      Mode mode,
      MarketSnapshot snapshot,
      Portfolio portfolio,
      AiDecisionService.Assessment decision, Instant deadline) {
    var data = snapshot.data();
    String outcome;
    boolean error = false;
    try {
      outcome = execute(id, portfolio, market, mode, decision, snapshot, deadline);
      portfolio = portfolios.load(id);
    } catch (RuntimeException e) {
      log.warn(
          "event=execution_failed portfolio=\"{}\" error={}", id, e.getClass().getSimpleName());
      outcome = "Ошибка исполнения, проверьте заявки";
      error = true;
      portfolio = portfolios.load(id);
    }
    return new Result(
        id,
        market.symbol(),
        market.currency(),
        snapshot.time(),
        data,
        decision.side(),
        decision.reason(),
        outcome,
        Balance.of(portfolio),
        error);
  }

  private String execute(
      String id,
      Portfolio portfolio,
      Market market,
      Mode mode,
      AiDecisionService.Assessment decision, MarketSnapshot snapshot, Instant deadline) {
    Side side = decision.side();
    if (market == Market.STOCK && side == Side.SELL && portfolio.qty().signum() > 0) {
      var type = switch (decision.reason()) {
        case "Стоп-лосс" -> SberMarket.Type.STOP_LOSS_TRIGGERED;
        case "Фиксация прибыли" -> SberMarket.Type.TAKE_PROFIT_TRIGGERED;
        default -> null;
      };
      if (type != null)
        events.publishEvent(new SberMarket.Event(type, Instant.now(), null, portfolio.mark().doubleValue()));
    }
    double quantity = risk.size(portfolio, market, side);
    if (quantity > 0 && active())
      return orders.execute(
          id, portfolio, market, mode, side, quantity, properties.offlineDemo(), decision.reason(), snapshot, deadline);
    if (!active()) return "Движок остановлен";
    return switch (side) {
      case HOLD -> "Ожидание";
      case SELL -> "Нет позиции для продажи";
      case BUY ->
          portfolio.qty().signum() > 0 ? "Позиция уже открыта" : "Недостаточно лимита или средств";
    };
  }

  private Result protect(String id, Market market, Mode mode, Portfolio p, MarketSnapshot snapshot) {
    var quote = marketData.quote(market, snapshot);
    var deadline = quote.expires();
    p.update(quote.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    if (snapshot.time() > p.candle()) p.recordCandle(snapshot.time());
    String limit = risk.limit(p);
    if (limit.isEmpty()) return null;
    if (snapshot.data() == null) {
      UUID quoteId = UUID.nameUUIDFromBytes((market.symbol() + "|" + quote.at())
          .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      snapshot = new MarketSnapshot(p.candle(), null, false, List.of(), quoteId, quote.at());
    }
    return executeDecision(id, market, mode, snapshot, p,
        new AiDecisionService.Assessment(Side.SELL, limit), deadline);
  }

  @EventListener
  void price(SberMarket.Event event) {
    if (event.type() == SberMarket.Type.PRICE_UPDATED) priceChanged.set(true);
  }

  @Scheduled(fixedDelay = 1000)
  void checkUpdates() {
    if (priceChanged.getAndSet(false)) protectPositions();
  }

  // Runs on another scheduler thread even while assess() waits for the provider.
  @Scheduled(fixedDelay = 30000, initialDelay = 30000)
  public void protectPositions() {
    if (!active()) return;
    for (var market : properties.markets())
      for (var mode : properties.modes()) {
        if (mode == Mode.MULTI_AGENT || properties.external(market, mode)) continue;
        String id = properties.id(market, mode);
        try {
          var p = portfolios.load(id);
          if (p.positionSide() != PositionSide.LONG || portfolios.pending(id).isPresent()) continue;
          // A stale or missing candle must not disable last-price protection.
          var snapshot = properties.demo() ? marketData.read(market)
              : new MarketSnapshot(p.candle(), null);
          protect(id, market, mode, p, snapshot);
        } catch (RuntimeException e) {
          log.warn("event=protection_failed portfolio={} error={}", id, e.getClass().getSimpleName());
        }
      }
  }

  @Scheduled(fixedDelay = 30000)
  public void reconcile() {
    if (portfolios.ownsEngine()) orders.reconcile();
  }
}
