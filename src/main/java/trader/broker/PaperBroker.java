package trader.broker;

import java.math.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.*;
import trader.portfolio.Book.Fill;

@Component
public record PaperBroker(Options c) {
  public Fill paper(Side side, double qty, BigDecimal price) {
    var slip = BigDecimal.valueOf(c.slippage());
    var execution =
        price.multiply(side == Side.BUY ? BigDecimal.ONE.add(slip) : BigDecimal.ONE.subtract(slip));
    return new Fill(
        qty,
        execution,
        execution.multiply(BigDecimal.valueOf(qty)).multiply(BigDecimal.valueOf(c.fee())));
  }
}
