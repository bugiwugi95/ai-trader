package trader.market.client;


import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import trader.TestSettings;
import trader.client.*;
import trader.portfolio.repository.PortfolioRepository;

class SberFeedTest {
  final ObjectMapper mapper = new ObjectMapper();
  final SberMarket book = new SberMarket(e -> {}, TestSettings.stock());
  final JsonHttpClient http = mock(JsonHttpClient.class);

  @Test
  void fragmentedStreamDisconnectAndRestFallback() throws Exception {
    var builder = mock(WebSocket.Builder.class, RETURNS_SELF);
    var ws = mock(WebSocket.class);
    when(http.webSocket(any())).thenReturn(builder);
    var listener = ArgumentCaptor.forClass(WebSocket.Listener.class);
    when(builder.buildAsync(any(), listener.capture()))
        .thenReturn(CompletableFuture.completedFuture(ws));
    when(ws.sendText(any(), eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
    var stream = new SberStream(http, book, mapper, "fixture");
    book.status(true, Instant.now());
    stream.connect();
    var callback = listener.getValue();
    callback.onOpen(ws);
    String price =
        """
        {"figi":"BBG004730N88","price":{"units":"300","nano":0},"time":"%s"}
        """
            .formatted(Instant.now());
    callback.onText(ws, "{\"lastPrice\":" + price.replaceFirst("20[0-9]{2}-", "2099-") + "}", true);
    assertFalse(stream.fresh());
    callback.onText(ws, "{\"lastPrice\":", false);
    callback.onText(ws, price + "}", true);
    assertTrue(stream.fresh());
    Instant captured = Instant.now().minusMillis(1);
    assertEquals(300, book.current(Instant.now()).price());
    callback.onError(ws, new IllegalStateException());
    assertFalse(stream.fresh());
    assertThrows(IllegalStateException.class, () -> book.current(Instant.now()));
    var api = mock(TInvestClient.class);
    var repo = mock(PortfolioRepository.class);
    when(repo.running()).thenReturn(false);
    when(repo.managedPosition(anyString())).thenReturn(true);
    when(repo.ownsEngine()).thenReturn(true);
    when(api.stock(eq("MarketDataService/GetTradingStatus"), any()))
        .thenReturn(
            mapper.readTree(
                """
        {"figi":"BBG004730N88","tradingStatus":"SECURITY_TRADING_STATUS_NORMAL_TRADING"}
        """));
    when(api.stock(eq("MarketDataService/GetLastPrices"), any()))
        .thenReturn(mapper.readTree("{\"lastPrices\":[" + price.replace("300\"", "301\"") + "]}"));
    var feed = new TInvestMarketDataClient(api, TestSettings.stock(), book, repo, stream);
    feed.refresh();
    assertEquals(301, feed.quote().price());
    assertTrue(feed.invalidatedAfter(captured));
    callback.onText(ws, "{\"lastPrice\":" + price + "}", true);
    assertEquals(301, feed.quote().price());
    assertTrue(feed.invalidatedAfter(captured));
    when(api.stock(eq("MarketDataService/GetTradingStatus"), any()))
        .thenThrow(new IllegalStateException());
    feed.refresh();
    assertThrows(IllegalStateException.class, feed::quote);
    assertTrue(feed.closed());
  }
}
