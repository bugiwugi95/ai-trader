package trader.config;

import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetSocketAddress;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@Profile("render")
class RenderHealth {
  private final int port;
  private HttpServer server;

  RenderHealth(@Value("${PORT:10000}") int port, TradingProperties options) {
    if (options.stockSandbox() || options.cryptoTestnet())
      throw new IllegalStateException("Render supports paper trading only");
    this.port = port;
  }

  @EventListener(ApplicationReadyEvent.class)
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 16);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            boolean health = "/health".equals(exchange.getRequestURI().getRawPath());
            boolean read =
                switch (exchange.getRequestMethod()) {
                  case "GET", "HEAD" -> true;
                  default -> false;
                };
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(!health ? 404 : read ? 200 : 405, -1);
          }
        });
    server.start();
  }

  int port() {
    return server.getAddress().getPort();
  }

  @PreDestroy
  void stop() {
    if (server != null) server.stop(0);
  }
}
