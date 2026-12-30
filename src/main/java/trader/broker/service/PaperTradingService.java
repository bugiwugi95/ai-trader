package trader.broker.service;

import java.math.*;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio;
import trader.portfolio.model.Portfolio.OrderFill;

@Service
public record PaperTradingService(TradingProperties properties) {
  // entry includes the actual opening costs. Only the closing fill is hypothetical.
  public BigDecimal netIfClosed(Portfolio p, BigDecimal quote) {
    var fill = execute(p.shorted() ? Side.BUY : Side.SELL, p.qty().doubleValue(), quote);
    var spread = p.shorted() ? p.entry().subtract(fill.price()) : fill.price().subtract(p.entry());
    return spread.multiply(p.qty()).subtract(fill.fee());
  }

  public BigDecimal breakEvenQuote(Portfolio p) {
    // Paper execution is linear in quote. Round towards the first non-losing SBER tick.
    var unit = execute(p.shorted() ? Side.BUY : Side.SELL, 1, BigDecimal.ONE);
    var factor = p.shorted() ? unit.price().add(unit.fee()) : unit.price().subtract(unit.fee());
    return p.entry().divide(factor, 2, p.shorted() ? RoundingMode.FLOOR : RoundingMode.CEILING);
  }

  public OrderFill execute(Side side, double qty, BigDecimal price) {
    var slip = BigDecimal.valueOf(properties.slippage());
    var execution =
        price.multiply(side == Side.BUY ? BigDecimal.ONE.add(slip) : BigDecimal.ONE.subtract(slip));
    return new OrderFill(
        qty,
        execution,
        execution.multiply(BigDecimal.valueOf(qty)).multiply(BigDecimal.valueOf(properties.fee())));
  }
}
