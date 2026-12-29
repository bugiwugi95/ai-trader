package trader.telegram.client;

import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import trader.client.JsonHttpClient;
import trader.config.*;
import trader.telegram.mapper.Ui;

@Component
public class TelegramClient {
  private final JsonHttpClient httpClient;
  private final TelegramNavigation navigation;
  private final String token = System.getenv("TELEGRAM_BOT_TOKEN");
  private final long owner;

  public long owner() {
    return owner;
  }

  public TelegramClient(
      JsonHttpClient httpClient, TradingProperties options, TelegramNavigation navigation) {
    this.navigation = navigation;
    if (!options.demo()) TradingProperties.secret("TELEGRAM_BOT_TOKEN");
    this.httpClient = httpClient;
    owner = enabled() ? Long.parseLong(TradingProperties.secret("TELEGRAM_ALLOWED_USER_ID")) : 0;
    if (enabled() && owner <= 0)
      throw new IllegalArgumentException("Нужен положительный Telegram ID");
  }

  public boolean enabled() {
    return token != null && !token.isBlank();
  }

  public com.fasterxml.jackson.databind.JsonNode call(String method, Object payload) {
    var response =
        httpClient.request("https://api.telegram.org/bot" + token + "/" + method, payload);
    if (!response.path("ok").asBoolean()) throw new IllegalStateException();
    return response.required("result");
  }

  public void show(String message, String screen) {
    if (!enabled()) {
      LoggerFactory.getLogger(TelegramClient.class).info("{}", message);
      return;
    }
    for (String page : Ui.pages(message))
      call(
          "sendMessage",
          Map.of(
              "chat_id",
              owner,
              "text",
              page,
              "parse_mode",
              "HTML",
              "link_preview_options",
              Map.of("is_disabled", true),
              "reply_markup",
              navigation.keyboard(screen)));
  }

  public void edit(long id, String message, String screen) {
    if (id > 0 && message.length() <= 4000) {
      try {
        call("editMessageText", Map.of("chat_id", owner, "message_id", id,
            "text", message, "parse_mode", "HTML", "reply_markup", navigation.keyboard(screen)));
        return;
      } catch (RuntimeException unavailable) {
        // Old messages may no longer be editable.
      }
    }
    show(message, screen);
  }

  public void send(String message) {
    try {
      show(message, "/trades");
    } catch (Exception e) {
      LoggerFactory.getLogger(TelegramClient.class)
          .warn("Ошибка уведомления Telegram ({})", e.getClass().getSimpleName());
    }
  }
}
