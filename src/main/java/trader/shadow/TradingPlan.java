package trader.shadow;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import trader.config.TradingProperties.*;
import trader.market.SberMarket.Frame;
import trader.research.StrategyRegistry.*;

public record TradingPlan(UUID id, long version, UUID snapshot, String symbol, Proposal proposal, long evidenceId,
    String entry, String exit, String cancel, Instant expires, Limits limits, int maxExecutions) {
  public enum State {
    DRAFT, REVIEW, APPROVED, ACTIVE, TRIGGERED, EXECUTED, REJECTED, EXPIRED, INVALIDATED, CANCELLED
  }
  public enum Verdict { APPROVE, VETO, UNCERTAIN }
  public enum Reason { OK, DATA, RISK, EDGE, CONFLICT }
  public record Review(Verdict verdict, Reason reason) {
    public Review {
      if ((verdict == Verdict.APPROVE) != (reason == Reason.OK)) throw new IllegalArgumentException();
    }
  }
  public record Limits(double position, double dailyLoss, double drawdown, double stopLoss,
      double takeProfit, double fee, double slippage) {}
  public record Proposal(Spec spec, Frame frame, TradeAction action, BigDecimal low, BigDecimal high,
      int seconds) {
    public Proposal {
      if (action == TradeAction.OPEN_SHORT || seconds < 30 || seconds > 900
          || low.signum() <= 0 || low.compareTo(high) > 0 || high.compareTo(BigDecimal.valueOf(1e9)) > 0
          || low.scale() > 9 || high.scale() > 9 || low.scale() < -9 || high.scale() < -9
          || (spec.id() == Id.NO_TRADE) != (action == TradeAction.HOLD))
        throw new IllegalArgumentException();
    }
    boolean includes(BigDecimal price) {
      return low.compareTo(price) <= 0 && high.compareTo(price) >= 0;
    }
  }
}
