package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import trader.market.model.TechnicalIndicators;
import trader.trading.dto.CycleReport;

public final class CycleFormatter {
  private CycleFormatter() {}

  public static String summary(CycleReport report, String mode, BigDecimal profit, String tokens) {
    var out =
        new StringBuilder("📊 <b>Сводка · ").append(time(report.startedAt())).append(" Самары</b>\n");
    out.append(
        report.hasErrors()
            ? "🟠 Есть ошибки анализа"
            : report.nextAt() == null ? "Сводка по событию или остановке" : "🟢 Система работает");
    out.append("\nРежим: ").append(mode).append("\n\nСбербанк — ");
    var data = indicators(report);
    out.append(data == null ? "нет свежей цены" : number(data.price(), 2) + " ₽");
    if (report.waitingReason().isEmpty()) {
      for (var result : report.results()) out.append("\n\n").append(StrategyText.line(result));
    } else out.append("\n").append(report.waitingReason()).append(". Ожидаем новые данные.");
    long trades = report.results().stream().filter(StrategyText::filled).count();
    out.append("\nСделок: ").append(trades)
        .append(" · сегодня ").append(signed(profit));
    if (tokens != null) out.append("\nТокены цикла: ").append(tokens);
    if (report.nextAt() != null) out.append("\nСледующий анализ: ").append(time(report.nextAt()));
    return out.toString();
  }

  public static TechnicalIndicators indicators(CycleReport report) {
    return report.results().stream()
        .map(CycleReport.Result::indicators)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }

  public static String analysis(CycleReport report, Instant next) {
    var out =
        new StringBuilder("🔍 <b>Анализ рынка · Сбербанк</b>\n")
            .append("Снимок цикла · ").append(date(report.startedAt()))
            .append(" · Самара\n");
    var d = indicators(report);
    if (d != null) {
      out.append("\nЦена анализа: ")
          .append(number(d.price(), 2))
          .append(" ₽\nСигнал алгоритма: ")
          .append(action(d.side()));
      out.append("\nRSI ")
          .append(number(d.rsi(), 2))
          .append("\nEMA ")
          .append(number(d.fast(), 2))
          .append(" / ")
          .append(number(d.slow(), 2))
          .append("\nMACD ")
          .append(number(d.macd(), 3))
          .append("\nСигнальная линия: ")
          .append(number(d.signal(), 3));
    }
    for (var result : report.results()) out.append("\n\n").append(StrategyText.line(result));
    if (next != null) out.append("\nСледующий анализ: ").append(time(next));
    return out.toString();
  }
}
