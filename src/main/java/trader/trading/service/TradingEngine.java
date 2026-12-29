package trader.trading.service;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import trader.ai.exception.InvalidDecisionException;
import trader.ai.service.AiDecisionService;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.market.service.MarketDataService;
import trader.market.service.MarketDataService.MarketSnapshot;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.PortfolioRepository;
import trader.risk.service.RiskService;
import trader.trading.dto.CycleReport.*;
import trader.trading.repository.CycleRepository;

@Service
public class TradingEngine {
  private final ApplicationEventPublisher events;

  public record Extremes(SberMarket.Event low, SberMarket.Event high) {}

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
      CycleRepository history,
      ApplicationEventPublisher events) {
    this.events = events;
    this.properties = properties;
    this.portfolios = portfolios;
    this.risk = risk;
    this.marketData = marketData;
    this.orders = orders;
    this.advisor = advisor;
    this.history = history;
    for (var market : properties.markets()) {
      var ids = new LinkedHashMap<String, Mode>();
      for (var mode : properties.modes()) ids.put(properties.id(market, mode), mode);
      protectedIds.put(market, ids);
    }
  }

  private static final Logger log = LoggerFactory.getLogger(TradingEngine.class);

  private final Map<Market, Map<String, Mode>> protectedIds = new EnumMap<>(Market.class);

  @PostConstruct
  void init() {
    portfolios.configure(properties);
    var existing = portfolios.openOrPending();
    for (var market : properties.markets()) {
      properties.maintenanceIds(market).forEach((id, mode) -> {
        if (existing.contains(id)) protectedIds.get(market).put(id, mode);
      });
    }
    for (var market : properties.markets())
      for (var mode : properties.modes())
        portfolios.init(
            properties.id(market, mode), market == Market.STOCK ? 100000 : properties.usdt(), mode);
  }

  public boolean eventDriven() {
    return !properties.demo() && properties.markets().equals(Set.of(Market.STOCK));
  }

  public boolean active() {
    return portfolios.ownsEngine() && !portfolios.algoDisabled()
        && (properties.offlineDemo() || portfolios.running());
  }

  public synchronized List<Result> analyze() {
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
        // MULTI_AGENT has its own market events, plan lifecycle and paper fills.
        if (mode == Mode.MULTI_AGENT && !properties.demo()) continue;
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
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          snapshot.time(),
          data,
          Side.HOLD,
          "MULTI_AGENT · см. /agents",
          "Ожидание",
          Balance.of(portfolio),
          false);
    if (portfolio.candle() > snapshot.time()) {
      return previousResult(id, market, snapshot, portfolio);
    }
    if (portfolio.candle() == snapshot.time()) {
      if (portfolio.positionSide() == PositionSide.LONG && portfolios.pending(id).isEmpty()) {
        var protection = protect(id, market, mode, portfolio, snapshot, null);
        if (protection != null) return protection;
      }
      return previousResult(id, market, snapshot, portfolio);
    }
    Instant expires = snapshot.expires(properties.demo());
    if (!Instant.now().isBefore(expires))
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          snapshot.time(),
          data,
          Side.HOLD,
          "Снимок устарел",
          "Ожидание",
          Balance.of(portfolio),
          true);
    portfolio.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));

    boolean pending = portfolios.pending(id).isPresent();
    if (pending)
      return new Result(
          id,
          market.symbol(),
          market.currency(),
          snapshot.time(),
          data,
          null,
          "Заявка на сверке",
          "Заявка на сверке",
          Balance.of(portfolio),
          false);
    portfolio.recordCandle(snapshot.time());
    portfolios.claim(id, portfolio, properties.offlineDemo());
    String limit = risk.limit(portfolio);
    AiDecisionService.Assessment decision;
    try {
      decision =
          limit.isEmpty()
              ? advisor.assess(
                  id,
                  mode,
                  market.symbol(),
                  snapshot,
                  portfolio,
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
      return executeDecision(
          id, market, mode, snapshot, portfolio, decision, snapshot.captured(), false);
    var quote = marketData.quote(market, snapshot);
    Instant deadline = quote.expires();
    portfolio.update(quote.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    String protection = risk.limit(portfolio);
    if (!protection.isEmpty()) decision = new AiDecisionService.Assessment(Side.SELL, protection);
    else {
      if (!limit.isEmpty()) decision = new AiDecisionService.Assessment(Side.HOLD, "Лимит снят");
      if (expires.isBefore(deadline)) deadline = expires;
      if (!Instant.now().isBefore(deadline))
        return new Result(
            id,
            market.symbol(),
            market.currency(),
            snapshot.time(),
            data,
            Side.HOLD,
            "Решение устарело",
            "Ожидание",
            Balance.of(portfolios.load(id)),
            true);
    }
    return executeDecision(id, market, mode, snapshot, portfolio, decision, deadline, false);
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
      AiDecisionService.Assessment decision,
      Instant deadline,
      boolean protective) {
    var data = snapshot.data();
    String outcome;
    boolean error = false;
    try {
      outcome = execute(id, portfolio, market, mode, decision, snapshot, deadline, protective);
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
      AiDecisionService.Assessment decision,
      MarketSnapshot snapshot,
      Instant deadline,
      boolean protective) {
    Side side = decision.side();
    if (market == Market.STOCK && side == Side.SELL && portfolio.qty().signum() > 0) {
      var type =
          switch (decision.reason()) {
            case "Стоп-лосс" -> SberMarket.Type.STOP_LOSS_TRIGGERED;
            case "Фиксация прибыли" -> SberMarket.Type.TAKE_PROFIT_TRIGGERED;
            default -> null;
          };
      if (type != null)
        events.publishEvent(
            new SberMarket.Event(type, Instant.now(), null, portfolio.mark().doubleValue()));
    }
    double quantity = risk.size(portfolio, market, side);
    boolean running = active();
    boolean guard =
        !running
            && protective
            && side == Side.SELL
            && !properties.demo()
            && !properties.external(market, mode)
            && portfolios.ownsEngine();
    if (quantity > 0 && (running || guard))
      return orders.execute(
          id,
          portfolio,
          market,
          mode,
          side,
          quantity,
          properties.offlineDemo() || guard,
          decision.reason(),
          snapshot,
          deadline);
    if (!running) return "Движок остановлен";
    return switch (side) {
      case HOLD -> "Ожидание";
      case SELL -> "Нет позиции для продажи";
      case BUY ->
          portfolio.qty().signum() > 0 ? "Позиция уже открыта" : "Недостаточно лимита или средств";
    };
  }

  private Result protect(
      String id,
      Market market,
      Mode mode,
      Portfolio p,
      MarketSnapshot snapshot,
      Extremes extremes) {
    var quote = marketData.quote(market, snapshot);
    var deadline = quote.expires();
    var today = LocalDate.now(ZoneId.of("Europe/Moscow"));
    String crossed = "";
    if (extremes != null) {
      // Retain transient breaches, never fill at an earlier observed extreme.
      for (var event : List.of(extremes.low(), extremes.high())) {
        if (event.at().toEpochMilli() <= p.openedMillis()) continue;
        if (event.at().isAfter(quote.at())) throw new IllegalStateException("Нет новой цены");
        p.update(event.price(), today);
        crossed = risk.limit(p);
        if (!crossed.isEmpty()) break;
      }
    }
    p.update(quote.price(), today);
    if (snapshot.time() > p.candle()) p.recordCandle(snapshot.time());
    String limit = risk.limit(p);
    if (limit.isEmpty()) limit = crossed;
    if (limit.isEmpty()) return null;
    if (snapshot.data() == null) {
      UUID quoteId =
          UUID.nameUUIDFromBytes(
              (market.symbol() + "|" + quote.at())
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      snapshot = new MarketSnapshot(p.candle(), null, false, List.of(), quoteId, quote.at());
    }
    return executeDecision(
        id,
        market,
        mode,
        snapshot,
        p,
        new AiDecisionService.Assessment(Side.SELL, limit),
        deadline,
        true);
  }

  // Runs on another scheduler thread even while assess() waits for the provider.
  @Scheduled(fixedDelay = 30000, initialDelay = 30000)
  public void protectPositions() {
    protectPriceBatch(null);
  }

  public boolean protectPriceBatch(Extremes batch) {
    if (!portfolios.ownsEngine() || portfolios.halted() || properties.demo() && !active()) return true;
    boolean processed = true;
    for (var market : properties.markets())
      for (var account : protectedIds.get(market).entrySet()) {
        if (batch != null && market != Market.STOCK) continue;
        var mode = account.getValue();
        if (mode == Mode.MULTI_AGENT || properties.external(market, mode)) continue;
        String id = account.getKey();
        try {
          var p = portfolios.load(id);
          if (p.positionSide() != PositionSide.LONG || portfolios.pending(id).isPresent()) continue;
          // A stale or missing candle must not disable last-price protection.
          var snapshot =
              properties.demo() ? marketData.read(market) : new MarketSnapshot(p.candle(), null);
          var result = protect(id, market, mode, p, snapshot, batch);
          if (result != null && result.error()) processed = false;
        } catch (RuntimeException e) {
          processed = false;
          log.warn(
              "event=protection_failed portfolio={} error={}", id, e.getClass().getSimpleName());
        }
      }
    return processed;
  }

  @Scheduled(fixedDelay = 30000)
  public void reconcile() {
    if (portfolios.ownsEngine()) orders.reconcile();
  }
}
