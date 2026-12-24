package trader.trading;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import trader.config.TradingProperties.Side;
import trader.market.TechnicalIndicators;
import trader.portfolio.Portfolio;

public record CycleReport(
    Instant startedAt, Instant nextAt, List<Result> results, boolean hasErrors) {
  public record Balance(BigDecimal equity, BigDecimal cash, BigDecimal quantity) {
    static Balance of(Portfolio p) {
      return new Balance(p.equity(), p.cash(), p.qty());
    }
  }

  public record Result(
      String portfolio,
      String symbol,
      String currency,
      Long candle,
      TechnicalIndicators indicators,
      Side decision,
      String rationale,
      String outcome,
      Balance balance,
      boolean error) {}
}
