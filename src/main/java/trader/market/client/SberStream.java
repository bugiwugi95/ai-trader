package trader.market.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.WebSocket;
import java.time.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;
import trader.client.JsonHttpClient;
import trader.client.TInvestClient;

/** Optional read-only last-price feed. REST stays available without streaming credentials. */
@Component
final class SberStream {
  private static final URI ENDPOINT =
      URI.create(
          "wss://invest-public-api.tbank.ru/ws/"
              + "tinkoff.public.invest.api.contract.v1.MarketDataStreamService/MarketDataStream");
  private final String token;
  private final JsonHttpClient http;
  private final SberMarket book;
  private final ObjectMapper mapper;
  private Instant retry = Instant.EPOCH;
  private Instant lastPrice = Instant.EPOCH;
  private Instant activity = Instant.EPOCH;
  private WebSocket socket;
  private long generation;
  private boolean connecting;

  SberStream(
      JsonHttpClient http,
      SberMarket book,
      ObjectMapper mapper,
      @org.springframework.beans.factory.annotation.Value("${TINVEST_STREAM_TOKEN:}")
          String token) {
    this.token = token;
    this.http = http;
    this.book = book;
    this.mapper = mapper;
  }

  synchronized boolean fresh() {
    return socket != null && Instant.now().isBefore(lastPrice.plusSeconds(15));
  }

  synchronized void connect() {
    if (token == null || token.isBlank()) return;
    if (socket != null && activity.plusSeconds(45).isBefore(Instant.now())) lost(generation);
    if (connecting || socket != null || retry.isAfter(Instant.now())) return;
    connecting = true;
    long ticket = ++generation;
    try {
      http.webSocket(ENDPOINT)
          .header("Authorization", "Bearer " + token)
          .subprotocols("json")
          .connectTimeout(Duration.ofSeconds(6))
          .buildAsync(ENDPOINT, new Listener(ticket))
          .whenComplete(
              (ws, error) -> {
                if (error != null) lost(ticket);
              });
    } catch (RuntimeException e) {
      lost(ticket);
    }
  }

  @PreDestroy
  synchronized void close() {
    generation++;
    connecting = false;
    lastPrice = Instant.EPOCH;
    if (socket != null) socket.abort();
    socket = null;
  }

  private synchronized void lost(long ticket) {
    if (ticket != generation) return;
    close();
    retry = Instant.now().plusSeconds(30);
    book.disconnected();
  }

  private final class Listener implements WebSocket.Listener {
    private final long ticket;
    private final StringBuilder buffer = new StringBuilder();

    Listener(long ticket) {
      this.ticket = ticket;
    }

    public void onOpen(WebSocket ws) {
      synchronized (SberStream.this) {
        if (ticket != generation) {
          ws.abort();
          return;
        }
        connecting = false;
        socket = ws;
        activity = Instant.now();
      }
      ws.sendText(
              """
          {"subscribeLastPriceRequest":{"subscriptionAction":"SUBSCRIPTION_ACTION_SUBSCRIBE",
           "instruments":[{"instrumentId":"%s"}]}}
          """
                  .formatted(TInvestClient.FIGI),
              true)
          .whenComplete(
              (sent, error) -> {
                if (error != null) lost(ticket);
              });
      ws.request(1);
    }

    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      try {
        if (buffer.length() + data.length() > 16384) throw new IllegalArgumentException();
        buffer.append(data);
        if (last) {
          var message = mapper.readTree(buffer.toString());
          buffer.setLength(0);
          synchronized (SberStream.this) {
            if (ticket != generation) return null;
            activity = Instant.now();
            if (message.has("error")) throw new IllegalStateException();
            if (message.has("subscribeLastPriceResponse")) {
              var ack =
                  message
                      .get("subscribeLastPriceResponse")
                      .required("lastPriceSubscriptions")
                      .required(0);
              if (!"SUBSCRIPTION_STATUS_SUCCESS".equals(ack.path("subscriptionStatus").asText()))
                throw new IllegalStateException();
            }
            if (message.has("lastPrice")) {
              var quote = TInvestMarketDataClient.parse(message.get("lastPrice"));
              if (book.price(quote, activity)) lastPrice = quote.at();
            }
          }
        }
        ws.request(1);
      } catch (Exception e) {
        lost(ticket);
      }
      return null;
    }

    public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
      lost(ticket);
      return null;
    }

    public void onError(WebSocket ws, Throwable error) {
      lost(ticket);
    }
  }
}
