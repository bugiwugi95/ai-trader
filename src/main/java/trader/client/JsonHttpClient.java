package trader.client;

import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import org.springframework.stereotype.Component;

@Component
public class JsonHttpClient {
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
  private final ObjectMapper mapper;

  public JsonHttpClient(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  public JsonNode request(String url, Object payload, String... headers) {
    try {
      var requestBuilder =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(Duration.ofSeconds(30))
              .header("Accept", "application/json");
      if (headers.length > 0) requestBuilder.headers(headers);
      if (payload != null) {
        if (!(payload instanceof String)) requestBuilder.header("Content-Type", "application/json");
        requestBuilder.POST(
            HttpRequest.BodyPublishers.ofString(
                payload instanceof String s ? s : JsonWriter.write(mapper, payload)));
      }
      var response = client.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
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
