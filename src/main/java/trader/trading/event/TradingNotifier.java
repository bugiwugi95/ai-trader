package trader.trading.event;

import java.math.BigDecimal;
import trader.config.TradingProperties.Side;
import trader.portfolio.model.Portfolio.OrderFill;
import trader.trading.dto.CycleReport;

public interface TradingNotifier {
  void planActivated(trader.shadow.model.TradingPlan plan);

  void critical(String message);

  void cycleCompleted(CycleReport report);

  record Receipt(
      String id, Side side, OrderFill fill, BigDecimal balance, BigDecimal profit, String reason) {}

  void orderSettled(Receipt receipt);
}
