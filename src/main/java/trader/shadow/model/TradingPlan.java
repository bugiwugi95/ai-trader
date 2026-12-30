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
  public TradingPlan {
    if (decision != null && !proposal.equals(decision.proposal(proposal.hourMsk())))
      throw new IllegalArgumentException("PLAN_MISMATCH");
  }

  public TradingPlan(UUID id, long version, UUID snapshot, String symbol, Proposal proposal,
      long evidenceId, long confirmationId, String entry, String exit, String cancel, Instant expires,
      Limits limits, int maxExecutions, boolean paper) {
    this(id, version, snapshot, symbol, proposal, evidenceId, confirmationId, entry, exit,
        cancel, expires, limits, maxExecutions, paper, null);
  }

  public static final class InvalidDecisionPrices extends IllegalArgumentException {
    public final String values;

    private InvalidDecisionPrices(String rule, TradeAction action, BigDecimal low, BigDecimal high,
        BigDecimal stop, BigDecimal target, BigDecimal cancelAt) {
      super(rule);
      values = " action=" + action + " low=" + low + " high=" + high
          + " stop=" + stop + " target=" + target + " cancelAt=" + cancelAt;
    }
  }

  public record Decision(Frame frame, TradeAction action, BigDecimal low, BigDecimal high,
      int seconds, BigDecimal stop, BigDecimal target, BigDecimal cancelAt, String reason) {
    public Decision {
      try {
        new Proposal(null, frame, action, low, high, seconds, 0);
      } catch (IllegalArgumentException e) {
        if (!"PRICE_RANGE".equals(e.getMessage()) && !"PRICE_SCALE".equals(e.getMessage())) throw e;
        throw new InvalidDecisionPrices(e.getMessage(), action, low, high, stop, target, cancelAt);
      }
      if (reason.isBlank() || reason.length() > 180 || !reason.matches(".*[А-Яа-яЁё].*"))
        throw new IllegalArgumentException("REASON");
      for (var level : java.util.List.of(stop, target, cancelAt))
        if (level.scale() > 9 || level.scale() < -9 || level.signum() < 0
            || level.compareTo(BigDecimal.valueOf(1e9)) > 0)
          throw new InvalidDecisionPrices("PRICE_RANGE", action, low, high, stop, target, cancelAt);
      boolean valid = switch (action) {
        case OPEN_LONG -> stop.signum() > 0 && stop.compareTo(cancelAt) <= 0
            && cancelAt.compareTo(low) < 0 && target.compareTo(high) > 0;
        case OPEN_SHORT -> target.signum() > 0 && target.compareTo(low) < 0 && stop.compareTo(cancelAt) >= 0
            && cancelAt.compareTo(high) > 0;
        case CLOSE, HOLD -> cancelAt.signum() == 0 && stop.signum() == 0 && target.signum() == 0;
      };
      if (!valid) throw new InvalidDecisionPrices("LEVELS", action, low, high, stop, target, cancelAt);
    }

    public Proposal proposal(int hour) {
      return new Proposal(null, frame, action, low, high, seconds, hour);
    }

    public boolean safe(Limits limits) {
      if (stop.signum() == 0) return true;
      var one = BigDecimal.ONE;
      var fee = BigDecimal.valueOf(limits.fee());
      var slip = BigDecimal.valueOf(limits.slippage());
      var loss = BigDecimal.valueOf(limits.stopLoss());
      var profit = BigDecimal.valueOf(limits.takeProfit());
      var cost = one.add(fee).multiply(one.add(slip));
      var proceeds = one.subtract(fee).multiply(one.subtract(slip));
      if (action == TradeAction.OPEN_SHORT) {
        var entry = low.multiply(proceeds);
        return stop.multiply(cost).compareTo(entry.multiply(one.add(loss))) <= 0
            && target.multiply(cost).compareTo(entry) < 0
            && target.compareTo(high.multiply(proceeds).multiply(one.subtract(profit))) >= 0;
      }
      var entry = high.multiply(cost);
      return stop.multiply(proceeds).compareTo(entry.multiply(one.subtract(loss))) >= 0
          && target.multiply(proceeds).compareTo(entry) > 0
          && target.compareTo(low.multiply(cost).multiply(one.add(profit))) <= 0;
    }

    public boolean cancelled(BigDecimal price) {
      return !hit(price).isEmpty() || switch (action) {
        case OPEN_LONG -> price.compareTo(cancelAt) <= 0;
        case OPEN_SHORT -> price.compareTo(cancelAt) >= 0;
        default -> false;
      };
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
