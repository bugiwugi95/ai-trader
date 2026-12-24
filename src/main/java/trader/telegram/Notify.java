package trader.telegram;

import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import trader.config.*;

@Component
public class Notify {
  private final Web web;
  private final String token = System.getenv("TELEGRAM_BOT_TOKEN");
  final long owner;

  public Notify(Web web) {
    this.web = web;
    owner = enabled() ? Long.parseLong(Options.secret("TELEGRAM_ALLOWED_USER_ID")) : 0;
    if (enabled() && owner <= 0)
      throw new IllegalArgumentException("Нужен положительный Telegram ID");
  }

  boolean enabled() {
    return token != null && !token.isBlank();
  }

  com.fasterxml.jackson.databind.JsonNode call(String method, Object payload) {
    var response = web.request("https://api.telegram.org/bot" + token + "/" + method, payload);
    if (!response.path("ok").asBoolean()) throw new IllegalStateException();
    return response.required("result");
  }

  public void send(String message) {
    if (!enabled()) {
      LoggerFactory.getLogger(Notify.class).info("{}", message);
      return;
    }
    try {
      call("sendMessage", Map.of("chat_id", owner, "text", message));
    } catch (Exception e) {
      LoggerFactory.getLogger(Notify.class)
          .warn("Ошибка уведомления Telegram ({})", e.getClass().getSimpleName());
    }
  }
}
