package trader.shadow.dto;

import trader.config.TradingProperties.*;
import trader.research.strategy.StrategyRegistry.*;

public final class AgentResponse {
  private AgentResponse() {}

  public enum Change {
    NEW,
    STABLE,
    STRONGER,
    WEAKER,
    REVERSAL
  }

  public record Observation(
      Regime regime, TradeAction opportunity, Change change, boolean reconsider) {}

  public record Analysis(trader.market.client.SberMarket.Frame frame, TradeAction opportunity,
                         String pattern) {
    public Analysis {
      if (pattern.isBlank() || pattern.length() > 120 || pattern.chars().anyMatch(Character::isISOControl))
        throw new IllegalArgumentException("PATTERN");
    }
  }

  public enum Pattern {
    TREND_CONTINUATION,
    FAILED_BREAKOUT,
    REVERSAL,
    SESSION_EFFECT
  }

  public record Hypothesis(Pattern pattern, Spec spec, int alternative) {
    public Hypothesis {
      if (spec.id() == Id.NO_TRADE || spec.value() == alternative)
        throw new IllegalArgumentException("HYPOTHESIS");
      new Spec(spec.id(), spec.version(), alternative);
    }
  }
}
