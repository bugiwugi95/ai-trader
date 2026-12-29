package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.util.Set;
import trader.config.TradingProperties.Side;
import trader.trading.dto.CycleReport.Result;

public final class StrategyText {
  private StrategyText() {}

  private static final Set<String> LIMITS =
      Set.of("Максимальная просадка", "Дневной убыток", "Стоп-лосс", "Фиксация прибыли");

  public static boolean filled(Result result) {
    return result.outcome().startsWith("Исполнено ");
  }

  private static boolean detailed(String reason) {
    return reason.startsWith("GigaChat-") || reason.startsWith("EMA ");
  }

  public static String tradeReason(String reason, Side side) {
    if (LIMITS.contains(reason))
      return "Сработала защита: " + reason.toLowerCase(java.util.Locale.ROOT);
    if (detailed(reason)) return html(reason);
    if (reason.startsWith("Сверка")) return "Исполнение подтверждено при сверке";
    return side == Side.BUY
        ? "Выполнены условия покупки по движению цены"
        : "Выполнены условия продажи по движению цены";
  }

  public static String actionTaken(Result r) {
    if (filled(r)) return r.decision() == Side.SELL ? "Акции проданы" : "Акции куплены";
    if (r.outcome().contains("сверк")) return "Ожидается подтверждение";
    if (r.error()) return "Сделка не подтверждена";
    return "Ожидает";
  }

  public static String reason(Result r) {
    if (filled(r)) return tradeReason(r.rationale(), r.decision());
    if (r.indicators() == null && r.error()) return "Ошибка получения котировок Т-Инвестиций";
    if (r.outcome().equals("Свеча уже обработана") || r.outcome().equals("Нет новой свечи"))
      return "Новых данных о цене пока нет";
    if (r.outcome().equals("Рынок закрыт")) return "Рынок закрыт";
    if (LIMITS.contains(r.rationale()))
      return "Ограничение риска: "
          + r.rationale().toLowerCase(java.util.Locale.ROOT)
          + ". "
          + html(r.outcome());
    if (r.error()) {
      if (r.rationale().equals("Лимит токенов")) return "Исчерпан доступный лимит токенов";
      if (r.rationale().equals("Ошибка API GigaChat")) return "Не удалось получить ответ GigaChat";
      if (r.rationale().startsWith("Некорректный ответ")) return "Ответ модели не прошёл проверку";
      if (r.outcome().contains("исполнения"))
        return "Не удалось подтвердить исполнение, нужна сверка";
      return "Не удалось завершить анализ";
    }
    String explanation = detailed(r.rationale()) ? html(r.rationale()) : "";
    if (r.outcome().equals("Ожидание")) return explanation.isEmpty() ? "Ожидание" : explanation;
    String outcome =
        switch (r.outcome()) {
          case "Нет позиции для продажи" -> "Нет акций для продажи";
          case "Недостаточно лимита или средств" ->
              "Покупка заблокирована: не хватает денег или превышен лимит позиции";
          case "Позиция уже открыта",
              "Рынок закрыт",
              "Заявка на сверке",
              "Остановлено до отправки",
              "Остановка или заявка уже зарегистрирована" ->
              r.outcome();
          case "Движок остановлен" -> "Торговля остановлена";
          case "Отправлено на сверку" -> "Заявка ожидает подтверждения";
          default -> "Нет подтверждённой сделки";
        };
    return explanation.isEmpty() ? outcome : outcome + ". " + explanation;
  }

  public static String line(Result r) {
    return "<b>"
        + strategy(r.portfolio())
        + "</b>\n"
        + action(r.decision())
        + ". "
        + actionTaken(r)
        + ". "
        + reason(r)
        + ".";
  }
}
