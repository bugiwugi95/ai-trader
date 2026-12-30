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
    return breakEvenQuote(p.shorted(), p.entry());
  }

  private BigDecimal breakEvenQuote(boolean shorted, BigDecimal entry) {
    // Paper execution is linear in quote. Round towards the first non-losing SBER tick.
    var unit = execute(shorted ? Side.BUY : Side.SELL, 1, BigDecimal.ONE);
    var factor = shorted ? unit.price().add(unit.fee()) : unit.price().subtract(unit.fee());
    return entry.divide(factor, 2, shorted ? RoundingMode.FLOOR : RoundingMode.CEILING);
  }

  // Both costs are proportional to size, so the sign is identical for every positive lot count.
  public record EntryEstimate(BigDecimal breakEvenQuote, BigDecimal fees, BigDecimal slippage,
      BigDecimal net) {}

  public EntryEstimate estimateEntry(boolean shorted, BigDecimal quote, BigDecimal target) {
    var buy = execute(Side.BUY, 1, shorted ? target : quote);
    var sell = execute(Side.SELL, 1, shorted ? quote : target);
    var entry = shorted ? sell.price().subtract(sell.fee()) : buy.price().add(buy.fee());
    var gross = shorted ? quote.subtract(target) : target.subtract(quote);
    var spread = sell.price().subtract(buy.price());
    var fees = buy.fee().add(sell.fee());
    return new EntryEstimate(breakEvenQuote(shorted, entry), fees, gross.subtract(spread),
        spread.subtract(fees));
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
