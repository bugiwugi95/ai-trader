package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.util.*;
import trader.config.TradingProperties.*;
import trader.shadow.repository.AgentMemory.LastResult;
import trader.shadow.repository.ShadowPlanRepository.Summary;
import java.time.Instant;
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

  public static String role(AgentRole role) {
    return switch (role) {
      case OBSERVER -> "Наблюдатель · Lite";
      case TRADER -> "Трейдер · Max";
      case REVIEWER -> "Архив проверки";
      case ANALYST -> "Аналитик · Ultra";
      case RESEARCHER -> "Исследователь · Pro";
    };
  }

  private static String label(String code) {
    return switch (Objects.toString(code, "")) {
      case "TREND" -> "тренд";
      case "RANGE" -> "боковое движение";
      case "EXPANSION" -> "расширение диапазона";
      case "NEW" -> "новый сигнал";
      case "STABLE" -> "без изменений";
      case "STRONGER" -> "усиление";
      case "WEAKER" -> "ослабление";
      case "REVERSAL" -> "разворот";
      case "TREND_CONTINUATION" -> "продолжение тренда";
      case "FAILED_BREAKOUT" -> "ложный пробой";
      case "SESSION_EFFECT" -> "эффект времени сессии";
      case "TREND_FOLLOWING" -> "следование тренду";
      case "MEAN_REVERSION" -> "возврат к среднему";
      case "BREAKOUT" -> "пробой";
      case "HOLD", "NO_TRADE" -> "без сделки";
      case "OPEN_LONG" -> "открыть Long";
      case "OPEN_SHORT" -> "открыть Short";
      case "CLOSE" -> "закрыть позицию";
      case "APPROVE" -> "одобрено";
      case "VETO" -> "отклонено";
      case "UNCERTAIN", "DATA" -> "недостаточно данных";
      case "OK" -> "проверка пройдена";
      case "RISK" -> "риск";
      case "EDGE" -> "недостаточное преимущество";
      case "CONFLICT" -> "противоречие";
      case "NO_HISTORY" -> "нет истории рынка";
      case "BUDGET" -> "не хватило на резерв";
      case "ZERO_BUDGET" -> "нулевой лимит";
      case "EXHAUSTED" -> "лимит исчерпан или занят резервами";
      case "HISTORY_GAP" -> "пропуски свечей после повторной загрузки";
      case "HISTORY_SHORT" -> "менее 160 закрытых свечей";
      case "HISTORY_SOURCE" -> "не подтверждены данные Т-Инвестиций";
      case "GIGACHAT" -> "ошибка доступа или запроса GigaChat";
      case "JSON_PARSE" -> "ошибка разбора JSON";
      case "INVALID_FIELDS" -> "поля или значения ответа не прошли проверку";
      case "INVALID_REPLY" -> "генерация не завершена или расход не подтверждён";
      case "TIMEOUT" -> "истекло время ожидания ответа";
      case "QUEUE" -> "запрос отклонён очередью";
      case "STALE_QUOTE" -> "котировка старше 60 секунд";
      case "INVALID_OR_STALE" -> "ответ некорректен или устарел";
      case "UNAVAILABLE" -> "ответ недоступен";
      case "INTERRUPTED", "RESTART_OR_STOP", "GENERATION" -> "остановка или перезапуск";
      case "EXPERIMENT" -> "ошибка исследования";
      case "STALE_OR_INADMISSIBLE" -> "изменились данные, позиция или условия допуска";
      case "ZERO_SIZE_OR_RISK" -> "недостаточно средств на лот или достигнут лимит";
      case "LEVEL" -> "достигнут уровень отмены, стоп или цель";
      case "JAVA_FAILED", "JAVA" -> "проверка Java не пройдена";
      case "REVIEW_FAILED", "REVIEW_TIMEOUT" -> "контроль не завершён";
      case "DATA_GAP" -> "потеря потока или смена сессии";
      case "STALE", "SNAPSHOT_CHANGED" -> "данные изменились или устарели";
      case "ADMISSION" -> "нет допуска";
      case "DATA_OR_RISK" -> "данные или риск";
      case "RECONSIDER" -> "пересмотр";
      case "TTL" -> "срок истёк";
      case "SIGNAL" -> "сигнал выхода";
      case "IN_SAMPLE" -> "обучение";
      case "VALIDATION" -> "валидация";
      case "OUT_OF_SAMPLE" -> "контрольная выборка";
      case "FULL" -> "вся выборка";
      case "M1" -> "1 мин";
      case "M5" -> "5 мин";
      case "M15" -> "15 мин";
      case "H1" -> "1 ч";
      default -> "нет данных";
    };
  }

  public static String result(AgentRole role, List<LastResult> rows, boolean detail) {
    var row = rows.stream().filter(r -> r.role() == role).findFirst().orElse(null);
    String title = role(role) + " · ";
    if (row == null) return title + "Ожидает первого анализа";
    boolean success = "INTERPRETATION".equals(row.trust()) || "HYPOTHESIS".equals(row.trust());
    title += (success ? "успех " : "попытка ") + date(row.at()) + (row.current() ? "" : " · архив");
    if (!success) title += " · успех " + date(row.success());
    if (row.trust().equals("PENDING")) return title + " · нет ответа пока";
    if (row.trust().equals("REJECTED")) return title + " · " + label(row.reason());
    if (!detail) return title + (row.current() ? " · готово" : "");
    var r = row.result();
    var strategy = label(r.path("spec").path("id").asText());
    return title + "\n" + switch (role) {
      case OBSERVER -> label(r.path("regime").asText()) + " · " + label(r.path("change").asText())
          + " · " + label(r.path("opportunity").asText())
          + "\nLite предлагает пересмотр — " + (r.path("reconsider").asBoolean()
              || "REVERSAL".equals(r.path("change").asText()) ? "да" : "нет");
      case TRADER -> {
        String decision = r.path("action").asText();
        if (decision.equals("HOLD")) yield label(decision) + " · " + html(r.path("reason").asText());
        yield label(decision) + " · " + label(r.path("frame").asText())
            + "\nЦена " + number(r.path("low").decimalValue(), 2) + "–"
            + amount(r.path("high").decimalValue()) + (row.planExpiry() == null ? " · предложение на " + r.path("seconds").asInt() + " с"
                : " · до " + date(row.planExpiry()));
      }
      case ANALYST -> label(r.path("opportunity").asText()) + " · " + label(r.path("frame").asText())
          + " · " + html(r.path("pattern").asText());
      case REVIEWER -> label(r.path("verdict").asText()) + " · " + label(r.path("reason").asText());
      case RESEARCHER -> r.has("lessons") ? "Разбор сделок · /experience"
          : label(r.path("pattern").asText()) + " · " + strategy;
    };
  }

  public static String plan(Optional<Summary> latest) {
    if (latest.isEmpty()) return "Плана пока нет";
    var s = latest.get();
    var p = s.plan();
    var state = switch (s.state()) {
      case DRAFT -> "черновик";
      case REVIEW -> "на проверке";
      case APPROVED -> "одобрен";
      case ACTIVE -> "ожидает условий";
      case TRIGGERED -> "условия сработали";
      case EXECUTED -> p.paper() ? "исполнен в Paper" : "наблюдение завершено";
      case REJECTED -> "отклонён";
      case EXPIRED -> "истёк";
      case INVALIDATED -> "утратил силу";
      case CANCELLED -> "отменён";
    };
    return "Последний план · " + (p.paper() ? "Paper" : "Shadow") + " · " + state
        + (s.current() ? "" : " · архив")
        + "\n" + label(p.proposal().action().name()) + " · " + (p.decision() == null ? label(p.proposal().spec().id().name()) : "ИИ")
        + " · до " + date(p.expires())
        + (Instant.now().isBefore(p.expires()) ? "" : " (срок прошёл)")
        + (s.reason() == null || "PAPER".equals(s.reason()) ? "" : "\nПричина — " + label(s.reason()));
  }

  public static String tests(List<Map<String,Object>> tests) {
    var out = new StringBuilder("\nПроверки на истории");
    if (tests.isEmpty()) return out + " · нет доступных результатов";
    for (var test : tests)
      out.append("\n").append(label((String) test.get("strategy_id"))).append(" · ")
          .append(label((String) test.get("phase"))).append(" · ")
          .append(signed(new java.math.BigDecimal(test.get("profit").toString())));
    return out.toString();
  }

  public static String experiment(List<Usage> usage) {
    var out = new StringBuilder();
    out.append("\n\nЗа эксперимент ").append(count(usage.stream().mapToLong(Usage::total).sum()))
        .append(" · запросов ").append(count(usage.stream().mapToLong(Usage::requests).sum()));
    for (var u : usage)
      out.append("\n").append(model(u.model())).append(" · ").append(count(u.total()))
          .append(u.missing() > 0 ? " · без расхода в ответе " + count(u.missing()) : "");
    return out.toString();
  }
}
