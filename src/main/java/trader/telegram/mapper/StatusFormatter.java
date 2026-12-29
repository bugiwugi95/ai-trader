package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.time.Instant;
import java.util.*;
import trader.config.TradingProperties.Side;
import trader.portfolio.repository.ReportRepository.Contact;
import trader.trading.dto.CycleReport;

public final class StatusFormatter {
  private StatusFormatter() {}

  public static String state(boolean running, boolean busy) {
    if (!running) return "⏹ Торговля остановлена";
    return "🟢 Торговля запущена" + (busy ? " · идёт анализ алгоритма" : "");
  }

  public static String describe(CycleReport report) {
    if (!report.waitingReason().isEmpty()) return report.waitingReason();
    if (report.hasErrors())
      return report.results().stream()
          .filter(CycleReport.Result::error)
          .map(StrategyText::reason)
          .distinct()
          .reduce((a, b) -> a + ". " + b)
          .orElse("Анализ не завершён");
    if (report.results().stream()
        .anyMatch(
            r ->
                StrategyText.reason(r).startsWith("Ограничение риска")
                    || r.outcome().startsWith("Недостаточно лимита")))
      return "Сработало ограничение риска или размера позиции";
    if (report.results().stream().allMatch(r -> r.decision() == Side.HOLD))
      return "Нет подходящего сигнала";
    return "Анализ завершён";
  }

  public static String format(
      String state,
      String mode,
      Optional<CycleReport> last,
      Optional<CycleReport> success,
      Instant next,
      Optional<Contact> contact,
      boolean demo,
      String failure,
      int pending) {
    String market =
        demo
            ? "демонстрация"
            : last.map(
                    r ->
                        (CycleFormatter.indicators(r) == null && r.hasErrors()
                                ? "ошибка связи"
                                : CycleFormatter.indicators(r) == null ? "нет свежих данных" : "получены данные")
                            + " · "
                            + date(r.startedAt()))
                .orElse("нет данных");
    String ai =
        demo
            ? "демонстрация"
            : contact
                .map(
                    c ->
                        (c.responded() ? "ответ получен" : "ответ не подтверждён")
                            + " · "
                            + date(c.time()))
                .orElse("ещё не проверялся");
    String note = last.map(StatusFormatter::describe).orElse("Ожидаем первый анализ");
    if (failure != null && failure.contains("сводки")) note += ". Не удалось отправить сводку";
    else if (failure != null && !failure.equals("Ошибки анализа или исполнения"))
      note += ". Последний цикл прерван";
    return "📊 <b>Состояние</b>\n"
        + state
        + "\nСбербанк · "
        + mode
        + "\n\nПоследний цикл алгоритма: "
        + last.map(r -> date(r.startedAt())).orElse("нет данных")
        + "\n"
        + note
        + "\nУспешный анализ: "
        + success.map(r -> date(r.startedAt())).orElse("ещё не было")
        + (next == null ? "" : "\nСледующий анализ: " + date(next))
        + "\nВремя Самары\n\n<b>Последние события, не проверка связи</b>\nТ-Инвестиции: "
        + market
        + "\nGigaChat: "
        + ai
        + "\nБаза данных: доступна\nЗаявок на сверке: "
        + pending;
  }
}
