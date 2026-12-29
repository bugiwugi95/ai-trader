package trader.client;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import javax.net.ssl.*;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
public class JsonHttpClient {
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
  private final ObjectMapper mapper;

  private final HttpClient providerClient;

  public JsonHttpClient(ObjectMapper mapper, Environment environment)
      throws GeneralSecurityException, IOException {
    this.mapper = mapper;
    providerClient = environment.matchesProfiles("render") ? createProviderClient() : client;
  }

  private static HttpClient createProviderClient() throws GeneralSecurityException, IOException {
    var trust = KeyStore.getInstance(KeyStore.getDefaultType());
    trust.load(null);
    try (var input = new ClassPathResource("russian_trusted_root_ca.crt").getInputStream()) {
      trust.setCertificateEntry(
          "ru-root", CertificateFactory.getInstance("X.509").generateCertificate(input));
    }
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(trust);
    var context = SSLContext.getInstance("TLS");
    context.init(null, factory.getTrustManagers(), null);
    return HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .sslContext(context)
        .build();
  }

  HttpClient clientFor(URI uri) {
    return switch (uri.getHost()) {
      case "ngw.devices.sberbank.ru",
          "api.giga.chat",
          "sandbox-invest-public-api.tbank.ru",
          "invest-public-api.tbank.ru" ->
          providerClient;
      default -> client;
    };
  }

  public WebSocket.Builder webSocket(URI uri) {
    return clientFor(uri).newWebSocketBuilder();
  }

  public JsonNode request(String url, Object payload, String... headers) {
    try {
      var requestBuilder =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(
                  Duration.ofSeconds(url.equals("https://api.giga.chat/v1/tokens/count") ? 6 : 30))
              .header("Accept", "application/json");
      if (headers.length > 0) requestBuilder.headers(headers);
      if (payload != null) {
        if (!(payload instanceof String)) requestBuilder.header("Content-Type", "application/json");
        requestBuilder.POST(
            HttpRequest.BodyPublishers.ofString(
                payload instanceof String s ? s : JsonWriter.write(mapper, payload)));
      }
      var request = requestBuilder.build();
      var response =
          clientFor(request.uri())
              .send(
                  request,
                  HttpResponse.BodyHandlers.limiting(
                      HttpResponse.BodyHandlers.ofString(), 4L * 1024 * 1024));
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
