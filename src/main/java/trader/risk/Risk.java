package trader.risk;

import static java.math.BigDecimal.*;

import java.math.RoundingMode;
import org.springframework.stereotype.Component;
import trader.config.Options;
import trader.config.Options.*;
import trader.portfolio.Book;

@Component
public record Risk(Options c) {
  public String limit(Book b) {
    if (b.equity().compareTo(b.peak().multiply(ONE.subtract(valueOf(c.drawdown())))) <= 0)
      return "Максимальная просадка";
    if (b.equity().compareTo(b.opening().multiply(ONE.subtract(valueOf(c.dailyLoss())))) <= 0)
      return "Дневной убыток";
    if (b.qty().signum() > 0
        && b.mark().compareTo(b.entry().multiply(ONE.subtract(valueOf(c.stopLoss())))) <= 0)
      return "Стоп-лосс";
    if (b.qty().signum() > 0
        && b.mark().compareTo(b.entry().multiply(ONE.add(valueOf(c.takeProfit())))) >= 0)
      return "Фиксация прибыли";
    return "";
  }

  public double size(Book b, Market market, Side side) {
    if (side == Side.SELL) return b.qty().doubleValue();
    if (side != Side.BUY || b.qty().signum() > 0 || !limit(b).isEmpty()) return 0;
    var budget = b.cash().min(valueOf(c.position()).multiply(b.equity()));
    var step = valueOf(market.step());
    var cost =
        b.mark()
            .multiply(ONE.add(valueOf(c.slippage())))
            .multiply(ONE.add(valueOf(c.fee())))
            .multiply(step);
    return budget.divide(cost, 0, RoundingMode.FLOOR).multiply(step).doubleValue();
  }
}
