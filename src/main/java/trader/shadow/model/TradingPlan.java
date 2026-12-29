package trader.shadow.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket.Frame;
import trader.research.strategy.StrategyRegistry.*;

public record TradingPlan(
    UUID id,
    long version,
    UUID snapshot,
    String symbol,
    Proposal proposal,
    long evidenceId,
    long confirmationId,
    String entry,
    String exit,
    String cancel,
    Instant expires,
    Limits limits,
    int maxExecutions,
    boolean paper) {
  public enum State {
    DRAFT,
    REVIEW,
    APPROVED,
    ACTIVE,
    TRIGGERED,
    EXECUTED,
    REJECTED,
    EXPIRED,
    INVALIDATED,
    CANCELLED
  }

  public enum Verdict {
    APPROVE,
    VETO,
    UNCERTAIN
  }

  public enum Reason {
    OK,
    DATA,
    RISK,
    EDGE,
    CONFLICT
  }

  public record Review(Verdict verdict, Reason reason) {
    public Review {
      if ((verdict == Verdict.APPROVE) != (reason == Reason.OK))
        throw new IllegalArgumentException();
    }
  }

  public record Limits(
      double position,
      double dailyLoss,
      double drawdown,
      double stopLoss,
      double takeProfit,
      double fee,
      double slippage) {}

  public record Proposal(
      Spec spec,
      Frame frame,
      TradeAction action,
      BigDecimal low,
      BigDecimal high,
      int seconds,
      int hourMsk) {
    public Proposal {
      if (hourMsk < 0
          || hourMsk > 23
          || seconds < 30
          || seconds > 3600
          || (action == TradeAction.OPEN_SHORT || action == TradeAction.OPEN_LONG)
              && action != spec.action()
          || low.signum() <= 0
          || low.compareTo(high) > 0
          || high.compareTo(BigDecimal.valueOf(1e9)) > 0
          || low.scale() > 9
          || high.scale() > 9
          || low.scale() < -9
          || high.scale() < -9
          || (spec.id() == Id.NO_TRADE) != (action == TradeAction.HOLD))
        throw new IllegalArgumentException();
    }

    public boolean includes(BigDecimal price) {
      return low.compareTo(price) <= 0 && high.compareTo(price) >= 0;
    }
  }
}
