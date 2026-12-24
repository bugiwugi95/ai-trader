package trader.trading;

import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;

public interface TradingNotifier {
  void marketUnavailable(String symbol);

  void analysisFailed(String id);

  void riskLimitReached(String id, String limit);

  void insufficientBalance(String id);

  void orderSettled(String id, Side side, OrderFill fill);
}
