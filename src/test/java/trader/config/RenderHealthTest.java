package trader.config;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;

class RenderHealthTest {
  @Test
  void renderEnablesLocalExecutionAndKeepsExternalTradingOff() throws Exception {
    var env = new MockEnvironment();
    env.getPropertySources().addLast(new ResourcePropertySource("classpath:application-render.properties"));
    env.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
    var options = Binder.get(env).bind("agent", TradingProperties.class).get();
    assertFalse(options.demo());
    assertTrue(env.getProperty("agent.multi-paper", Boolean.class));
    for (var mode : options.modes()) assertFalse(options.external(TradingProperties.Market.STOCK, mode));
    assertNotEquals(options.id(TradingProperties.Market.STOCK, TradingProperties.Mode.ALGO),
        options.id(TradingProperties.Market.STOCK, TradingProperties.Mode.MULTI_AGENT));
  }

  @Test
  void exposesOnlyEmptyReadOnlyHealth() throws Exception {
    var env = new MockEnvironment();
    env.getPropertySources()
        .addLast(new ResourcePropertySource("classpath:application.properties"));
    var options = Binder.get(env).bind("agent", TradingProperties.class).get();
    var health = new RenderHealth(0, options);
    try (var client = HttpClient.newHttpClient()) {
      health.start();
      var base = URI.create("http://127.0.0.1:" + health.port());
      for (String path : new String[] {"/health", "/health/details", "/run"}) {
        var request = HttpRequest.newBuilder(base.resolve(path)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(path.equals("/health") ? 200 : 404, response.statusCode());
        assertEquals("", response.body());
      }
      var post =
          HttpRequest.newBuilder(base.resolve("/health"))
              .POST(HttpRequest.BodyPublishers.noBody())
              .build();
      assertEquals(405, client.send(post, HttpResponse.BodyHandlers.discarding()).statusCode());
    } finally {
      health.stop();
    }
    env.setProperty("agent.stock-sandbox", "true");
    var unsafe = Binder.get(env).bind("agent", TradingProperties.class).get();
    assertThrows(IllegalStateException.class, () -> new RenderHealth(0, unsafe));
  }
}
