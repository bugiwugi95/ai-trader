package trader.trading.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import trader.config.TradingProperties.Side;
import trader.market.model.TechnicalIndicators;
import trader.portfolio.model.Portfolio;

public record CycleReport(
    Instant startedAt, Instant nextAt, List<Result> results, boolean hasErrors) {
  public String waitingReason() {
    if (results.isEmpty() || results.stream().anyMatch(Result::error)) return "";
    String outcome = results.getFirst().outcome();
    if (!results.stream().allMatch(r -> outcome.equals(r.outcome()))) return "";
    return switch (outcome) {
      case "Нет новой свечи", "Свеча уже обработана" -> "Нет новой свечи";
      case "Рынок закрыт" -> outcome;
      default -> "";
    };
  }

  public record Balance(BigDecimal equity, BigDecimal cash, BigDecimal quantity) {
    public static Balance of(Portfolio p) {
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
