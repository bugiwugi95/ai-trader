package trader.trading;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import trader.ai.AiDecisionService;
import trader.broker.*;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.MarketDataService;
import trader.portfolio.*;
import trader.risk.RiskService;

@Service
public class TradingEngine {
  private final TradingProperties properties;
  private final PortfolioRepository portfolios;
  private final RiskService risk;
  private final MarketDataService marketData;
  private final OrderService orders;
  private final AiDecisionService advisor;
  private final TradingNotifier notifier;

  public TradingEngine(
      TradingProperties properties,
      PortfolioRepository portfolios,
      RiskService risk,
      MarketDataService marketData,
      OrderService orders,
      AiDecisionService advisor,
      TradingNotifier notifier) {
    this.properties = properties;
    this.portfolios = portfolios;
    this.risk = risk;
    this.marketData = marketData;
    this.orders = orders;
    this.advisor = advisor;
    this.notifier = notifier;
  }

  @PostConstruct
  void init() {
    portfolios.configure(properties);
    for (var m : properties.markets())
      for (var mode : properties.modes())
        portfolios.init(properties.id(m, mode), m == Market.STOCK ? 100000 : properties.usdt());
  }

  private boolean active() {
    return offline() || portfolios.running();
  }

  private boolean offline() {
    return properties.offlineDemo();
  }

  @Scheduled(
      fixedDelayString = "${agent.minutes}",
      timeUnit = java.util.concurrent.TimeUnit.MINUTES)
  public synchronized void cycle() {
    if (!active()) return;
    for (Market market : properties.markets()) {
      MarketDataService.MarketSnapshot snapshot;
      try {
        snapshot = marketData.read(market);
      } catch (Exception e) {
        LoggerFactory.getLogger(TradingEngine.class)
            .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
        notifier.marketUnavailable(market.symbol());
        continue;
      }
      for (Mode mode : properties.modes()) {
        String id = properties.id(market, mode);
        try {
          step(id, market, mode, snapshot);
        } catch (Exception e) {
          LoggerFactory.getLogger(TradingEngine.class)
              .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
          notifier.analysisFailed(id);
        }
      }
    }
  }

  void step(String id, Market market, Mode mode, MarketDataService.MarketSnapshot snapshot) {
    Portfolio portfolio = portfolios.load(id);
    if (portfolios.pending(id).isPresent() || portfolio.candle() >= snapshot.time() || !active())
      return;
    var data = snapshot.data();
    portfolio.update(data.price(), LocalDate.now(ZoneId.of("Europe/Moscow")));
    portfolio.recordCandle(snapshot.time());
    String limit = risk.limit(portfolio);
    Side side = data.side();
    if (!limit.isEmpty()) {
      notifier.riskLimitReached(id, limit);
      side = Side.SELL;
    }
    double qty = risk.size(portfolio, market, side);
    if (qty <= 0) {
      if (side == Side.BUY && portfolio.qty().signum() == 0) notifier.insufficientBalance(id);
      portfolios.save(id, portfolio);
      return;
    }
    if (limit.isEmpty()) {
      try {
        side = advisor.confirm(id, mode, market.symbol(), data);
      } catch (Exception e) {
        LoggerFactory.getLogger(TradingEngine.class)
            .warn("Ошибка цикла {} ({})", market, e.getClass().getSimpleName());
        portfolios.save(id, portfolio);
        throw e;
      }
    }
    if (side == Side.HOLD || !active()) {
      portfolios.save(id, portfolio);
      return;
    }
    orders.execute(id, portfolio, market, mode, side, qty, offline());
  }

  @Scheduled(fixedDelay = 30000)
  public synchronized void reconcile() {
    orders.reconcile();
  }
}
