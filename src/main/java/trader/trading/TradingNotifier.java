package trader.trading;

import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;

public interface TradingNotifier {
  void cycleCompleted(CycleReport report);

  void orderSettled(String id, Side side, OrderFill fill);
}
