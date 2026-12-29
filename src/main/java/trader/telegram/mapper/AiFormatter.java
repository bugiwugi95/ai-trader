package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.util.*;
import trader.ai.repository.DecisionRepository.BudgetUsage;
import trader.config.TradingProperties;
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
      case TRADER -> "Трейдер · Ultra";
      case REVIEWER -> "Контролёр · Max";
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
      case "BUDGET" -> "ограничение бюджета";
      case "INVALID_OR_STALE" -> "ответ некорректен или устарел";
      case "UNAVAILABLE" -> "ответ недоступен";
      case "INTERRUPTED", "RESTART_OR_STOP", "GENERATION" -> "остановка или перезапуск";
      case "EXPERIMENT" -> "ошибка исследования";
      case "JAVA" -> "проверка Java не пройдена";
      case "REVIEW_FAILED", "REVIEW_TIMEOUT" -> "контроль не завершён";
      case "DATA_GAP", "STALE", "SNAPSHOT_CHANGED" -> "данные изменились или устарели";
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
    title += date(row.at()) + (row.current() ? "" : " · архив");
    if (row.trust().equals("PENDING")) return title + " · нет ответа пока";
    if (row.trust().equals("REJECTED")) return title + " · " + label(row.reason());
    if (!detail) return title + (row.current() ? " · готово" : "");
    var r = row.result();
    var strategy = label(r.path("spec").path("id").asText());
    return title + "\n" + switch (role) {
      case OBSERVER -> label(r.path("regime").asText()) + " · " + label(r.path("change").asText())
          + " · " + label(r.path("opportunity").asText())
          + "\nПересмотр плана — " + (r.path("reconsider").asBoolean()
              || "REVERSAL".equals(r.path("change").asText()) ? "да" : "нет");
      case TRADER -> {
        String decision = r.path("action").asText();
        if (decision.equals("HOLD")) yield label(decision);
        yield label(decision) + " · " + strategy + " · " + label(r.path("frame").asText())
            + "\nЦена " + number(r.path("low").decimalValue(), 2) + "–"
            + amount(r.path("high").decimalValue()) + " · " + r.path("hourMsk").asInt()
            + " ч МСК" + (row.planExpiry() == null ? " · предложение на " + r.path("seconds").asInt() + " с"
                : " · до " + date(row.planExpiry()));
      }
      case REVIEWER -> label(r.path("verdict").asText()) + " · " + label(r.path("reason").asText());
      case RESEARCHER -> label(r.path("pattern").asText()) + " · " + strategy;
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
        + "\n" + label(p.proposal().action().name()) + " · " + label(p.proposal().spec().id().name())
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

  public static String tokens(List<Usage> usage, List<BudgetUsage> budgets, TradingProperties config) {
    long confirmed = budgets.stream().mapToLong(BudgetUsage::confirmed).sum();
    long reserved = budgets.stream().mapToLong(BudgetUsage::unknown).sum();
    long limit = config.totalLimit();
    long remaining = 0;
    var models = new StringBuilder();
    for (var model : List.of(Model.LITE, Model.ULTRA, Model.MAX, Model.PRO)) {
      long used = 0, cap = 0, reserve = 0;
      var split = new StringJoiner(" · ");
      for (var purpose : Purpose.values()) {
        var row = budgets.stream().filter(b -> b.model().equals(model.id) && b.purpose() == purpose)
            .findFirst().orElse(new BudgetUsage(model.id, purpose, 0, 0));
        long max = config.tokenLimit(model, purpose);
        used += row.confirmed();
        cap += max;
        reserve += row.unknown();
        remaining += Math.max(0, max - row.charged());
        if (max > 0 || row.charged() > 0)
          split.add((purpose == Purpose.TRADING ? "торг. " : "иссл. ") + count(row.confirmed())
              + " / " + count(max) + (row.unknown() == 0 ? "" : " + резерв " + count(row.unknown())));
      }
      models.append("\n").append(model(model.id).replace("GigaChat ", ""))
          .append(" — ").append(count(used)).append(" / ").append(count(cap));
      if (split.length() > 0 && split.toString().contains(" · ")) models.append("\n  ").append(split);
      else if (reserve > 0) models.append(" + резерв ").append(count(reserve));
    }
    var out = new StringBuilder("🧮 <b>Токены · локально за сутки</b>\nСегодня ")
        .append(count(confirmed)).append(" · резерв ").append(count(reserved))
        .append("\nС резервами ").append(count(confirmed + reserved)).append(" / ").append(count(limit))
        .append("\nОсталось ").append(count(Math.max(0, Math.min(remaining, limit - confirmed - reserved))))
        .append(models);
    for (var purpose : Purpose.values()) {
      long used = budgets.stream().filter(b -> b.purpose() == purpose).mapToLong(BudgetUsage::confirmed).sum();
      long cap = Arrays.stream(Model.values()).mapToLong(m -> config.tokenLimit(m, purpose)).sum();
      out.append(purpose == Purpose.TRADING ? "\nТорговля " : "\nИсследования ")
          .append(count(used)).append(" / ").append(count(cap));
    }
    out.append("\n\nЗа эксперимент ").append(count(usage.stream().mapToLong(Usage::total).sum()))
        .append(" · запросов ").append(count(usage.stream().mapToLong(Usage::requests).sum()));
    for (var u : usage)
      out.append("\n").append(model(u.model())).append(" · ").append(count(u.total()))
          .append(u.missing() > 0 ? " · без расхода в ответе " + count(u.missing()) : "");
    return out + "\nСброс в 01:00 Самары (00:00 МСК). Баланс GigaChat неизвестен.";
  }
}
