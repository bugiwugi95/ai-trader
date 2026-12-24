package trader.trading;

import java.math.BigDecimal;
import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;

public interface TradingNotifier {
  void cycleCompleted(CycleReport report);

  record Receipt(
      String id, Side side, OrderFill fill, BigDecimal balance, BigDecimal profit, String reason) {}

  void orderSettled(Receipt receipt);
}
