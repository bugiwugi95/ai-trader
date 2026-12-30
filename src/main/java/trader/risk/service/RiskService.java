package trader.risk.service;

import static java.math.BigDecimal.*;

import java.math.RoundingMode;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio;

@Service
public record RiskService(TradingProperties properties) {
  public String limit(Portfolio portfolio) {
    if (portfolio
            .equity()
            .compareTo(portfolio.peak().multiply(ONE.subtract(valueOf(properties.drawdown()))))
        <= 0) return "Максимальная просадка";
    if (portfolio
            .equity()
            .compareTo(portfolio.opening().multiply(ONE.subtract(valueOf(properties.dailyLoss()))))
        <= 0) return "Дневной убыток";
    boolean shorted = portfolio.shorted();
    if (!shorted && portfolio.qty().signum() <= 0) return "";
    var stop = valueOf(properties.stopLoss());
    var stopPrice = portfolio.entry().multiply(shorted ? ONE.add(stop) : ONE.subtract(stop));
    int vsStop = portfolio.mark().compareTo(stopPrice);
    if (shorted ? vsStop >= 0 : vsStop <= 0) return "Стоп-лосс";
    var target = valueOf(properties.takeProfit());
    var targetPrice = portfolio.entry().multiply(shorted ? ONE.subtract(target) : ONE.add(target));
    int vsTarget = portfolio.mark().compareTo(targetPrice);
    if (shorted ? vsTarget <= 0 : vsTarget >= 0) return "Фиксация прибыли";
    return "";
  }

  public double size(Portfolio portfolio, Market market, Side side) {
    if (portfolio.shorted() || portfolio.equity().signum() <= 0) return 0;
    if (side == Side.SELL) return portfolio.qty().doubleValue();
    if (side != Side.BUY || portfolio.qty().signum() > 0 || !limit(portfolio).isEmpty()) return 0;
    return affordableSize(portfolio, market);
  }

  public double maxPaperEntrySize(Portfolio portfolio) {
    if (portfolio.qty().signum() != 0 || portfolio.cash().signum() <= 0
        || portfolio.equity().signum() <= 0 || portfolio.mark().signum() <= 0) return 0;
    return affordableSize(portfolio, Market.STOCK);
  }

  private double affordableSize(Portfolio portfolio, Market market) {
    var budget = portfolio.cash().min(valueOf(properties.position()).multiply(portfolio.equity()));
    var step = valueOf(market.step());
    var cost =
        portfolio
            .mark()
            .multiply(ONE.add(valueOf(properties.slippage())))
            .multiply(ONE.add(valueOf(properties.fee())))
            .multiply(step);
    return budget.divide(cost, 0, RoundingMode.FLOOR).multiply(step).doubleValue();
  }
}
