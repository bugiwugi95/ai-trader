package trader.ai;

import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Model;

@Component
public class Giga implements AiProvider {
  private final Web web;
  private String token;
  private long expires;
  private final Set<String> available = new HashSet<>();

  private final Options c;

  public Giga(Web web, Options c) {
    this.c = c;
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

  public synchronized Reply ask(Model model, String prompt) {
    try {
      if (System.currentTimeMillis() + 60000 >= expires) refresh();
      if (!available.contains(model.id)) throw new IllegalStateException();
      var response =
          web.request(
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
      var usage = response.required("usage").required("total_tokens");
      if (!usage.isIntegralNumber() || !usage.canConvertToInt() || usage.asInt() < 1)
        throw new IllegalArgumentException("Нет данных о расходе токенов");
      var choice = response.path("choices").path(0);
      return new Reply(
          usage.asInt(),
          "stop".equals(choice.path("finish_reason").asText()),
          choice.path("message").path("content").textValue());
    } catch (RuntimeException e) {
      expires = 0;
      throw e;
    }
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!c.demo() && c.modes().stream().anyMatch(mode -> mode != Options.Mode.ALGO)) {
      Options.secret("GIGACHAT_AUTH_KEY");
    }
  }
}
