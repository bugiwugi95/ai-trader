package trader.telegram;

import java.time.*;
import java.time.format.DateTimeFormatter;
import trader.market.TechnicalIndicators;
import trader.trading.CycleReport;

final class CycleFormatter {
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.of("Europe/Moscow"));

  private CycleFormatter() {}

  static String time(Instant instant) {
    return instant == null ? "—" : TIME.format(instant) + " МСК";
  }

  static String format(CycleReport report, Instant next) {
    var out = new StringBuilder("Анализ · ").append(time(report.startedAt()));
    String previous = "";
    for (var result : report.results()) {
      if (!previous.equals(result.symbol())) {
        previous = result.symbol();
        out.append("\n\n").append(previous);
        var data = result.indicators();
        if (data != null)
          out.append(
              " %.2f %s\nRSI %.2f · EMA %.2f / %.2f\nMACD %.3f · сигнал %.3f\nТехника %s · %s"
                  .formatted(
                      data.price(),
                      result.currency(),
                      data.rsi(),
                      data.fast(),
                      data.slow(),
                      data.macd(),
                      data.signal(),
                      data.side(),
                      explain(data)));
      }
      out.append("\n")
          .append(result.portfolio())
          .append(" · ")
          .append(result.decision() == null ? "—" : result.decision())
          .append("\n");
      var reason = result.rationale();
      out.append(reason.length() > 180 ? reason.substring(0, 180) + "…" : reason)
          .append(" · ")
          .append(result.outcome());
      var balance = result.balance();
      if (balance != null)
        out.append(
            "\nКапитал %.2f %s · доступно %.2f · позиция %.8f"
                .formatted(
                    balance.equity(), result.currency(), balance.cash(), balance.quantity()));
    }
    return out.append("\n\nСледующий анализ: ").append(time(next)).toString();
  }

  private static String explain(TechnicalIndicators data) {
    return switch (data.side()) {
      case BUY -> "быстрая EMA выше медленной, MACD выше сигнала, RSI ниже верхней границы";
      case SELL -> "быстрая EMA ниже медленной, MACD ниже сигнала, RSI выше нижней границы";
      case HOLD -> "условия EMA, MACD и RSI не совпали";
    };
  }
}
