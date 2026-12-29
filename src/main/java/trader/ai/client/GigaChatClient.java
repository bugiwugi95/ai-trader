package trader.ai.client;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.ai.exception.InvalidDecisionException;
import trader.client.JsonHttpClient;
import trader.config.*;
import trader.config.TradingProperties.Model;

@Component
public class GigaChatClient implements AiProvider {
  private final JsonHttpClient httpClient;
  private String token;
  private long expires;
  private final Set<String> available = new HashSet<>();

  @org.springframework.beans.factory.annotation.Autowired
  public GigaChatClient(JsonHttpClient httpClient, TradingProperties properties) {
    this(httpClient);
    if (!properties.demo()
        && properties.modes().stream()
            .anyMatch(
                mode ->
                    mode == TradingProperties.Mode.SINGLE || mode == TradingProperties.Mode.CASCADE)
        && java.util.Arrays.stream(Model.values()).anyMatch(m -> properties.tokenLimit(m) > 0))
      TradingProperties.secret("GIGACHAT_AUTH_KEY");
  }

  public GigaChatClient(JsonHttpClient httpClient) {
    this.httpClient = httpClient;
  }

  public synchronized Set<String> checkModels() {
    refresh();
    return Set.copyOf(available);
  }

  private void refresh() {
    expires = 0;
    var response =
        httpClient.request(
            "https://ngw.devices.sberbank.ru:9443/api/v2/oauth",
            "scope=GIGACHAT_API_PERS",
            "Content-Type",
            "application/x-www-form-urlencoded",
            "RqUID",
            UUID.randomUUID().toString(),
            "Authorization",
            "Basic " + TradingProperties.secret("GIGACHAT_AUTH_KEY"));
    token = response.required("access_token").asText();
    long until = response.required("expires_at").asLong();
    if (token.isBlank() || until <= System.currentTimeMillis() + 60000)
      throw new IllegalStateException();
    available.clear();
    for (var model :
        httpClient
            .request("https://api.giga.chat/v1/models", null, "Authorization", "Bearer " + token)
            .required("data")) available.add(model.required("id").asText());
    expires = until;
  }

  @Override
  public synchronized int promptTokens(Model model, String prompt) {
    try {
      return count(model, prompt);
    } catch (RuntimeException e) {
      expires = 0;
      throw new IllegalStateException("Нет оценки токенов");
    }
  }

  private int count(Model model, String prompt) {
    if (System.currentTimeMillis() + 60000 >= expires) refresh();
    if (!available.contains(model.id)) throw new IllegalStateException();
    var count =
        httpClient
            .request(
                "https://api.giga.chat/v1/tokens/count",
                Map.of("model", model.id, "input", List.of(prompt)),
                "Authorization",
                "Bearer " + token)
            .required(0)
            .required("tokens");
    if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 1)
      throw new IllegalStateException("Нет оценки токенов");
    return count.intValue();
  }

  public synchronized Reply ask(Model model, String prompt) {
    try {
      if (System.currentTimeMillis() + 60000 >= expires) refresh();
      if (!available.contains(model.id)) throw new IllegalStateException();
      var response =
          httpClient.request(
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
      return decode(response);
    } catch (RuntimeException e) {
      expires = 0;
      throw e;
    }
  }

  public static Reply decode(JsonNode response) {
    if (response == null) throw new InvalidDecisionException("Пустой ответ API, сохранён резерв");
    var usage = response.path("usage").path("total_tokens");
    if (!usage.isIntegralNumber() || !usage.canConvertToInt() || usage.asInt() < 1)
      throw new InvalidDecisionException("Нет корректного usage.total_tokens, сохранён резерв");
    var choice = response.path("choices").path(0);
    return new Reply(
        usage.asInt(),
        "stop".equals(choice.path("finish_reason").asText()),
        choice.path("message").path("content").textValue());
  }
}
