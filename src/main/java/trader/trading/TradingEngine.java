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
import trader.market.MarketDataService;
import trader.market.MarketDataService.MarketSnapshot;
import trader.portfolio.*;
import trader.risk.RiskService;
import trader.trading.CycleReport.*;
import trader.trading.repository.CycleRepository;

@Service
public class TradingEngine {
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
      CycleRepository history) {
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
            properties.id(market, mode), market == Market.STOCK ? 100000 : properties.usdt());
  }

  public boolean active() {
    return properties.offlineDemo() || portfolios.running();
  }

  synchronized List<Result> analyze() {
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
    if (portfolio.candle() >= snapshot.time()) {
      return previousResult(id, market, snapshot, portfolio);
    }
    portfolio.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));

    boolean pending = portfolios.pending(id).isPresent();
    if (pending)
      return new Result(id, market.symbol(), market.currency(), snapshot.time(), data, null,
          "Заявка на сверке", "Заявка на сверке", Balance.of(portfolio), false);
    portfolio.recordCandle(snapshot.time());
    String limit = risk.limit(portfolio);
    AiDecisionService.Assessment decision;
    try {
      decision =
          limit.isEmpty()
              ? advisor.assess(id, mode, market.symbol(), snapshot, portfolio,
                  risk.size(portfolio, market, Side.BUY))
              : new AiDecisionService.Assessment(Side.SELL, limit);
    } catch (RuntimeException e) {
      portfolios.save(id, portfolio);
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
    return executeDecision(id, market, mode, snapshot, portfolio, decision);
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
      AiDecisionService.Assessment decision) {
    var data = snapshot.data();
    String outcome;
    boolean error = false;
    try {
      outcome = execute(id, portfolio, market, mode, decision);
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
      AiDecisionService.Assessment decision) {
    Side side = decision.side();
    double quantity = risk.size(portfolio, market, side);
    if (quantity > 0 && active())
      return orders.execute(
          id, portfolio, market, mode, side, quantity, properties.offlineDemo(), decision.reason());
    portfolios.save(id, portfolio);
    if (!active()) return "Движок остановлен";
    return switch (side) {
      case HOLD -> "Ожидание";
      case SELL -> "Нет позиции для продажи";
      case BUY ->
          portfolio.qty().signum() > 0 ? "Позиция уже открыта" : "Недостаточно лимита или средств";
    };
  }

  @Scheduled(fixedDelay = 30000)
  public synchronized void reconcile() {
    orders.reconcile();
  }
}
