package trader.telegram.handler;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.portfolio.repository.PortfolioRepository;
import trader.telegram.client.TelegramClient;
import trader.telegram.service.ReportService;
import trader.telegram.service.TelegramCommandService;

@Component
public class TelegramBot {
  private final PortfolioRepository portfolios;
  private final TelegramClient api;
  private final ReportService reports;
  private final TelegramCommandService updates;

  public TelegramBot(
      TelegramClient api,
      ReportService reports,
      TelegramCommandService updates,
      PortfolioRepository portfolios) {
    this.portfolios = portfolios;
    this.api = api;
    this.reports = reports;
    this.updates = updates;
  }

  @Scheduled(fixedDelay = 1000)
  public void poll() {
    if (!api.enabled() || !portfolios.ownsEngine()) return;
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
    boolean allowed = allowed(api.owner(), button ? event : message, message);
    String command = (button ? event.path("data") : message.path("text")).asText();
    var screen = updates.dispatch(next, allowed, command.strip(), button);
    if (screen == null) return;
    if (button)
      try {
        api.call("answerCallbackQuery", Map.of("callback_query_id", event.required("id").asText()));
      } catch (Exception ignored) {
        /* Истёк срок ответа на кнопку. */
      }
    var answer = reports.answer(screen);
    if (button) api.edit(message.path("message_id").asLong(), answer, screen);
    else api.show(answer, screen);
  }

  @Scheduled(cron = "0 55 23 * * *", zone = "Europe/Samara")
  public void daily() {
    if (api.enabled() && portfolios.ownsEngine() && reports.notificationsEnabled())
      api.show(reports.answer("/report"), "/report");
  }
}
