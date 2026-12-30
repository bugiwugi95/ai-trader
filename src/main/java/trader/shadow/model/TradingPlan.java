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
    boolean paper,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    Decision decision) {
  public TradingPlan(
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
    this(id, version, snapshot, symbol, proposal, evidenceId, confirmationId, entry, exit,
        cancel, expires, limits, maxExecutions, paper, null);
  }

  public record Decision(Frame frame, TradeAction action, BigDecimal low, BigDecimal high,
      int seconds, BigDecimal stop, BigDecimal target, String reason) {
    public Decision {
      new Proposal(null, frame, action, low, high, seconds, 0);
      if (reason.isBlank() || reason.length() > 180 || !reason.matches(".*[А-Яа-яЁё].*"))
        throw new IllegalArgumentException("REASON");
      for (var level : java.util.List.of(stop, target))
        if (level.scale() > 9 || level.scale() < -9 || level.signum() < 0
            || level.compareTo(BigDecimal.valueOf(1e9)) > 0)
          throw new IllegalArgumentException("PRICE_RANGE");
      boolean valid = switch (action) {
        case OPEN_LONG -> stop.signum() > 0 && stop.compareTo(low) < 0 && target.compareTo(high) > 0;
        case OPEN_SHORT -> target.signum() > 0 && target.compareTo(low) < 0 && stop.compareTo(high) > 0;
        case CLOSE, HOLD -> stop.signum() == 0 && target.signum() == 0;
      };
      if (!valid) throw new IllegalArgumentException("LEVELS");
    }

    public boolean safe(Limits limits) {
      if (stop.signum() == 0) return true;
      boolean sell = action == TradeAction.OPEN_SHORT;
      double cost = (1 + limits.fee()) * (1 + limits.slippage());
      double proceeds = (1 - limits.fee()) * (1 - limits.slippage());
      double worst = sell ? low.doubleValue() * proceeds : high.doubleValue() * cost;
      return sell
          ? stop.doubleValue() <= worst * (1 + limits.stopLoss())
              && target.doubleValue() * cost < worst && target.doubleValue() >= high.doubleValue() * proceeds * (1 - limits.takeProfit())
          : stop.doubleValue() >= worst * (1 - limits.stopLoss())
              && target.doubleValue() * proceeds > worst && target.doubleValue() <= low.doubleValue() * cost * (1 + limits.takeProfit());
    }

    public String hit(BigDecimal price) {
      if (stop.signum() == 0) return "";
      int direction = action == TradeAction.OPEN_LONG ? 1 : -1;
      if (direction * price.compareTo(stop) <= 0) return "Стоп-лосс";
      return direction * price.compareTo(target) >= 0 ? "Фиксация прибыли" : "";
    }
  }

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
        throw new IllegalArgumentException("VERDICT_REASON");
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
      if (hourMsk < 0 || hourMsk > 23 || seconds < 30 || seconds > 3600)
        throw new IllegalArgumentException("TIME_WINDOW");
      if (spec != null && (((action == TradeAction.OPEN_SHORT || action == TradeAction.OPEN_LONG)
              && action != spec.action())
          || (spec.id() == Id.NO_TRADE) != (action == TradeAction.HOLD)))
        throw new IllegalArgumentException("ACTION_SPEC");
      if (low.signum() <= 0 || low.compareTo(high) > 0 || high.compareTo(BigDecimal.valueOf(1e9)) > 0)
        throw new IllegalArgumentException("PRICE_RANGE");
      if (low.scale() > 9 || high.scale() > 9 || low.scale() < -9 || high.scale() < -9)
        throw new IllegalArgumentException("PRICE_SCALE");
    }

    public boolean includes(BigDecimal price) {
      return low.compareTo(price) <= 0 && high.compareTo(price) >= 0;
    }
  }
}
