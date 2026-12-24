package trader.config;

import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import org.springframework.stereotype.Component;

@Component
public class Web {
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
  private final ObjectMapper mapper;

  public Web(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  public String json(Object o) {
    try {
      return mapper.writeValueAsString(o);
    } catch (Exception e) {
      throw new IllegalArgumentException("Ошибка JSON", e);
    }
  }

  public JsonNode request(String url, Object payload, String... headers) {
    try {
      var b =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(Duration.ofSeconds(30))
              .header("Accept", "application/json");
      if (headers.length > 0) b.headers(headers);
      if (payload != null) {
        if (!(payload instanceof String)) b.header("Content-Type", "application/json");
        b.POST(
            HttpRequest.BodyPublishers.ofString(payload instanceof String s ? s : json(payload)));
      }
      var response = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200)
        throw new IllegalStateException("HTTP " + response.statusCode());
      return mapper.readTree(response.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Запрос прерван", e);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Сбой API", e);
    }
  }
}
