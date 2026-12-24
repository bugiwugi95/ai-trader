package trader.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.portfolio.*;

@Component
public class TelegramBot {
  private final TelegramClient api;
  private final ReportService reports;
  private final TelegramCommandService updates;

  public TelegramBot(TelegramClient api, ReportService reports, TelegramCommandService updates) {
    this.api = api;
    this.reports = reports;
    this.updates = updates;
  }

  static final String[] commands = {
    "start",
    "status",
    "portfolio",
    "trades",
    "analysis",
    "models",
    "tokens",
    "report",
    "settings",
    "run",
    "stop"
  };
  static final String[] labels = {
    "Меню",
    "Состояние",
    "Портфели",
    "Сделки",
    "Анализ",
    "Модели",
    "Токены",
    "Доходность",
    "Настройки",
    "Запустить",
    "Остановить"
  };

  private Object keyboard(String command) {
    var rows = new ArrayList<List<Map<String, String>>>();
    for (int i = 0; i < commands.length; i++) {
      if (i % 2 == 0) rows.add(new ArrayList<>());
      rows.getLast().add(Map.of("text", labels[i], "callback_data", "/" + commands[i]));
    }
    if (command.equals("/settings") || command.startsWith("/summaries_"))
      rows.add(
          List.of(
              Map.of("text", "Включить сводки", "callback_data", "/summaries_on"),
              Map.of("text", "Отключить сводки", "callback_data", "/summaries_off")));
    return Map.of("inline_keyboard", rows);
  }

  @Scheduled(fixedDelay = 1000)
  public void poll() {
    if (!api.enabled()) return;
    try {
      long offset = updates.offset();
      for (var update :
          api.call(
              "getUpdates",
              Map.of(
                  "timeout",
                  20,
                  "offset",
                  offset,
                  "allowed_updates",
                  List.of("message", "callback_query")))) handle(update);
    } catch (Exception e) {
      LoggerFactory.getLogger(TelegramBot.class)
          .warn("Ошибка опроса Telegram ({})", e.getClass().getSimpleName());
    }
  }

  static boolean allowed(long owner, JsonNode sender, JsonNode message) {
    return owner > 0
        && sender.path("from").path("id").asLong() == owner
        && message.path("chat").path("id").asLong() == owner
        && "private".equals(message.path("chat").path("type").asText());
  }

  void handle(JsonNode update) {
    long next = update.required("update_id").asLong() + 1;
    boolean button = update.has("callback_query");
    var event = button ? update.get("callback_query") : update;
    var message = event.path("message");
    boolean allowed = allowed(api.owner, button ? event : message, message);
    String command = (button ? event.path("data") : message.path("text")).asText();
    if (!updates.accept(next, allowed, command)) return;
    if (button)
      try {
        api.call("answerCallbackQuery", Map.of("callback_query_id", event.required("id").asText()));
      } catch (Exception ignored) {
        /* Истёк срок ответа на кнопку. */
      }
    api.call(
        "sendMessage",
        Map.of(
            "chat_id",
            api.owner,
            "text",
            reports.answer(command),
            "reply_markup",
            keyboard(command)));
  }

  @Scheduled(cron = "0 55 23 * * *", zone = "Europe/Moscow")
  public void daily() {
    if (reports.notificationsEnabled()) api.send(reports.answer("/report"));
  }
}
