package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.util.*;
import trader.ai.service.AiDecisionService;
import trader.config.TradingProperties.Side;
import trader.portfolio.repository.ReportRepository.*;
import trader.trading.dto.CycleReport;

public final class AiFormatter {
  private AiFormatter() {}

  public static String spent(List<ModelCall> calls) {
    long sum =
        calls.stream()
            .map(ModelCall::tokens)
            .filter(Objects::nonNull)
            .mapToLong(Integer::longValue)
            .sum();
    return count(sum)
        + (calls.stream().anyMatch(c -> c.tokens() == null) ? " (неполные данные)" : "");
  }

  public static String decisions(
      CycleReport report, List<ModelCall> calls, double threshold, boolean demo) {
    var out =
        new StringBuilder("🤖 <b>Решения ИИ</b>\nПоследний разбор · ")
            .append(date(report.startedAt()))
            .append(" · Самара");
    if (demo) out.append("\nДемонстрация · ответы смоделированы");
    for (var result : report.results()) {
      if (isAlgo(result.portfolio())) continue;
      out.append("\n\n<b>").append(strategy(result.portfolio())).append("</b>");
      var attempts = calls.stream().filter(c -> c.portfolio().equals(result.portfolio())).toList();
      if (attempts.isEmpty()) out.append("\nВ этом цикле модель не вызывалась.");
      for (int i = 0; i < attempts.size(); i++) {
        var call = attempts.get(i);
        out.append("\n\n").append(i + 1).append(". ").append(model(call.model()));
        if (call.action() != null) {
          out.append(" · ")
              .append(action(Side.valueOf(call.action())))
              .append("\nОбоснование модели: «")
              .append(html(call.reason()))
              .append("»")
              .append("\nУверенность: ")
              .append(number(call.confidence() * 100, 1))
              .append("%");
        } else
          out.append(
              call.verdict().startsWith("Отклонено")
                  ? " · Ответ не прошёл проверку"
                  : " · Нет подтверждённого ответа");
        out.append("\nТокены: ")
            .append(call.tokens() == null ? "расход неизвестен" : count(call.tokens()));
        if (i + 1 < attempts.size()) {
          String cause =
              call.review()
                  ? "модель запросила перепроверку"
                  : call.confidence() != null && call.confidence() < threshold
                      ? "уверенность ниже " + number(threshold * 100, 1) + "%"
                      : "ответ неоднозначен";
          out.append("\nСледующая модель: ").append(cause).append(".");
        }
      }
      out.append("\nИтог системы: ")
          .append(StrategyText.actionTaken(result))
          .append(". ")
          .append(StrategyText.reason(result))
          .append(".");
    }
    return out.toString();
  }

  public static String tokens(
      List<Usage> usage, List<ModelCall> calls, long used, long limit, boolean hasCycle) {
    var out =
        new StringBuilder("🧮 <b>Токены</b>\nПоследний цикл: ")
            .append(hasCycle ? spent(calls) : "нет данных");
    long total = 0, today = 0, requests = 0, missing = 0;
    for (var u : usage) {
      total += u.total();
      today += u.today();
      requests += u.requests();
      missing += u.missing();
    }
    out.append("\nСегодня: ")
        .append(count(today))
        .append("\nЗа эксперимент: ")
        .append(count(total))
        .append("\nЗапросов: ")
        .append(count(requests));
    for (var u : usage)
      out.append("\n\n<b>")
          .append(model(u.model()))
          .append("</b>\nСегодня: ")
          .append(count(u.today()))
          .append(" · всего: ")
          .append(count(u.total()))
          .append("\nЗапросов: ")
          .append(count(u.requests()));
    if (missing > 0) out.append("\nБез данных о расходе: ").append(missing);
    out.append("\n\n<b>Общий дневной лимит</b>\nИспользовано с резервами: ")
        .append(count(used))
        .append(" / ")
        .append(count(limit))
        .append("\nОсталось: ")
        .append(count(Math.max(0, limit - used)))
        .append("\nОбновление лимита в 01:00 по Самаре.");
    if (limit - used < AiDecisionService.RESERVE)
      out.append("\nНа следующий запрос не хватает лимита.");
    return out.toString();
  }
}
