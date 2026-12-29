package trader.broker.service;

import java.math.*;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio.OrderFill;

@Service
public record PaperTradingService(TradingProperties properties) {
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
