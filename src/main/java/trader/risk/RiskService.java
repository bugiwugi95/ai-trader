package trader.risk;

import static java.math.BigDecimal.*;

import java.math.RoundingMode;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.portfolio.Portfolio;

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
    if (!portfolio.shorted() && portfolio.qty().signum() > 0
        && portfolio
                .mark()
                .compareTo(portfolio.entry().multiply(ONE.subtract(valueOf(properties.stopLoss()))))
            <= 0) return "Стоп-лосс";
    if (!portfolio.shorted() && portfolio.qty().signum() > 0
        && portfolio
                .mark()
                .compareTo(portfolio.entry().multiply(ONE.add(valueOf(properties.takeProfit()))))
            >= 0) return "Фиксация прибыли";
    if (portfolio.shorted()) {
      if (portfolio.mark().compareTo(portfolio.entry().multiply(ONE.add(valueOf(properties.stopLoss()))))>=0)
        return "Стоп-лосс";
      if (portfolio.mark().compareTo(portfolio.entry().multiply(ONE.subtract(valueOf(properties.takeProfit()))))<=0)
        return "Фиксация прибыли";
    }
    return "";
  }

  public double size(Portfolio portfolio, Market market, Side side) {
    if (portfolio.shorted() || portfolio.equity().signum()<=0) return 0;
    if (side == Side.SELL) return portfolio.qty().doubleValue();
    if (side != Side.BUY || portfolio.qty().signum() > 0 || !limit(portfolio).isEmpty()) return 0;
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
