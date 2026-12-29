package trader.broker.client;

import java.math.*;
import java.util.*;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio.OrderFill;

public interface Broker {
  Market market();

  default void check(Side side, double qty, BigDecimal price) {}

  void submit(Side side, double qty, UUID key);

  Optional<OrderFill> lookup(UUID id);
}
