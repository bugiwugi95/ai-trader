package trader.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Model;

@Component
public class Giga {
  private final Web web;
  private String token;
  private long expires;
  private final Set<String> available = new HashSet<>();

  public Giga(Web web) {
    this.web = web;
  }

  private void refresh() {
    var response =
        web.request(
            "https://ngw.devices.sberbank.ru:9443/api/v2/oauth",
            "scope=GIGACHAT_API_PERS",
            "Content-Type",
            "application/x-www-form-urlencoded",
            "RqUID",
            UUID.randomUUID().toString(),
            "Authorization",
            "Basic " + Options.secret("GIGACHAT_AUTH_KEY"));
    token = response.required("access_token").asText();
    long until = response.required("expires_at").asLong();
    if (token.isBlank() || until <= System.currentTimeMillis() + 60000)
      throw new IllegalStateException();
    available.clear();
    for (var model :
        web.request("https://api.giga.chat/v1/models", null, "Authorization", "Bearer " + token)
            .required("data")) available.add(model.required("id").asText());
    expires = until;
  }

  public synchronized JsonNode ask(Model model, String prompt) {
    try {
      if (System.currentTimeMillis() + 60000 >= expires) refresh();
      if (!available.contains(model.id)) throw new IllegalStateException();
      return web.request(
          "https://api.giga.chat/v1/chat/completions",
          Map.of(
              "model",
              model.id,
              "messages",
              List.of(Map.of("role", "user", "content", prompt)),
              "max_tokens",
              256,
              "stream",
              false),
          "Authorization",
          "Bearer " + token);
    } catch (RuntimeException e) {
      expires = 0;
      throw e;
    }
  }
}
