package trader.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.portfolio.*;
import trader.telegram.repository.UpdateRepository;

@Component
public class Bot {
  private final Notify api;
  private final Reports reports;
  private final UpdateRepository updates;

  public Bot(Notify api, Reports reports, UpdateRepository updates) {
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

  private Object keyboard() {
    var rows = new ArrayList<List<Map<String, String>>>();
    for (int i = 0; i < commands.length; i++) {
      if (i % 2 == 0) rows.add(new ArrayList<>());
      rows.getLast().add(Map.of("text", labels[i], "callback_data", "/" + commands[i]));
    }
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
      LoggerFactory.getLogger(Bot.class)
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
    Boolean running =
        allowed
            ? switch (command) {
              case "/run" -> true;
              case "/stop" -> false;
              default -> null;
            }
            : null;
    if (!updates.accept(next, running) || !allowed) return;
    if (button)
      try {
        api.call("answerCallbackQuery", Map.of("callback_query_id", event.required("id").asText()));
      } catch (Exception ignored) {
        /* Истёк срок ответа на кнопку. */
      }
    api.call(
        "sendMessage",
        Map.of("chat_id", api.owner, "text", reports.answer(command), "reply_markup", keyboard()));
  }

  @Scheduled(cron = "0 55 23 * * *", zone = "Europe/Moscow")
  public void daily() {
    api.send(reports.answer("/report"));
  }
}
