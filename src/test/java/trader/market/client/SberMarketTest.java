package trader.market.client;

import static org.junit.jupiter.api.Assertions.*;
import static trader.market.client.SberMarket.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import trader.TestSettings;
import trader.market.client.MarketDataProvider.Quote;
import trader.research.service.Backtester;
import trader.research.strategy.StrategyRegistry;

class SberMarketTest {
  final Instant now = Instant.ofEpochSecond(1_800_000_000);
  final List<Event> events = new ArrayList<>();
  final SberMarket market = new SberMarket(e -> events.add((Event) e), TestSettings.stock());

  long count(Type type) {
    return events.stream().filter(e -> e.type() == type).count();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void sameBreakoutSignalAsBacktest(boolean shorted) {
    var spec = new StrategyRegistry.Spec(StrategyRegistry.Id.BREAKOUT, shorted ? 2 : 1, 10);
    var bars = new ArrayList<Backtester.Candle>();
    market.status(true, now);
    market.price(new Quote(300, now), now);
    for (Frame frame : List.of(Frame.M1, Frame.M5)) {
      var batch = new ArrayList<Bar>();
      for (int i = 140; i > 0; i--) {
        long t = now.getEpochSecond() - i * frame.seconds();
        double price = i == 1 ? shorted ? 298 : 302 : 300;
        batch.add(new Bar(t, price, 100, price + 1, price - 1));
        if (frame == Frame.M1)
          bars.add(
              new Backtester.Candle(
                  Instant.ofEpochSecond(t), price, price + 1, price - 1, price, 100));
      }
      market.merge(frame, batch, now);
    }
    assertEquals(spec.opening(), market.signal(Frame.M1, spec, now));
    bars.add(new Backtester.Candle(now, 300, 300, 300, 300, 100));
    var result =
        new Backtester(TestSettings.stock())
            .run(
                new Backtester.Dataset("SYNTHETIC", Frame.M1, bars),
                spec,
                new Backtester.Range(140, 141, Backtester.Phase.FULL),
                100000);
    assertEquals(now, result.trades().getFirst().entered());
  }

  @Test
  void replayOutOfOrderDisconnectAndStaleSession() {
    market.status(true, now.minusSeconds(1));
    var q = new Quote(301, now);
    market.price(q, now);
    market.price(q, now);
    market.price(new Quote(100, now.minusSeconds(1)), now);
    assertEquals(q, market.current(now));
    assertEquals(1, count(Type.PRICE_UPDATED));
    assertThrows(IllegalStateException.class, () -> market.current(now.plusSeconds(36)));
    assertEquals(1, count(Type.DATA_STALE));
    market.disconnected();
    assertThrows(IllegalStateException.class, () -> market.current(now));
    assertEquals(1, count(Type.CONNECTION_LOST));
    market.status(true, now.plusSeconds(61));
    market.price(q, now.plusSeconds(61));
    assertThrows(IllegalStateException.class, () -> market.current(now.plusSeconds(61)));
    market.price(new Quote(302, now.plusSeconds(62)), now.plusSeconds(62));
    assertEquals(302, market.current(now.plusSeconds(62)).price());
    market.status(false, now.plusSeconds(63));
    market.status(true, now.plusSeconds(60));
    assertThrows(IllegalStateException.class, () -> market.current(now.plusSeconds(63)));
  }

  @Test
  void boundedHistoryAcrossAllFramesAndOnlyLatestClosedBarTriggers() {
    market.status(true, now);
    market.price(new Quote(300, now), now);
    for (Frame frame : Frame.values()) {
      List<Bar> bars = new ArrayList<>();
      for (int i = 0; i <= 2000; i++)
        bars.add(new Bar(now.getEpochSecond() - i * frame.seconds, i == 0 ? 900 : 300, 10));
      market.merge(frame, bars, now);
      market.merge(frame, bars.reversed(), now);
      assertEquals(CAPACITY, market.closes(frame, now).size());
      assertEquals(300, market.indicators(frame).orElseThrow().price());
    }
    assertEquals(4, count(Type.CANDLE_CLOSED));
    market.merge(Frame.M1, List.of(new Bar(now.getEpochSecond(), 320, 1000)), now.plusSeconds(60));
    assertEquals(1, count(Type.VOLUME_SPIKE));
    assertEquals(1, count(Type.VOLATILITY_CHANGED));
    assertEquals(1, count(Type.REGIME_CHANGED));
  }

  @Test
  void missingBarBlocksEntryUntilRestReplayFillsHole() {
    long t = now.getEpochSecond();
    market.status(true, now.minusSeconds(3600));
    market.status(true, now);
    market.price(new Quote(300, now), now);
    List<Bar> bars = new ArrayList<>();
    for (int i = 45; i > 0; i--) if (i != 3) bars.add(new Bar(t - 60 * i, 300, 20));
    market.merge(Frame.M1, bars, now);
    assertTrue(market.due(Frame.M1, now));
    assertTrue(market.from(Frame.M1, now) <= t - 180);
    assertTrue(market.closes(Frame.M1, now).isEmpty());
    market.merge(Frame.M1, List.of(new Bar(t - 180, 302, 20)), now);
    assertEquals(45, market.closes(Frame.M1, now).size());
    assertEquals(1, count(Type.CANDLE_CLOSED));
  }

  @Test
  void quoteRequiresSber() throws Exception {
    var quote =
        new ObjectMapper()
            .readTree(
                """
        {"figi":"BBG004730N88","price":{"units":"300","nano":500000000},"time":"2026-01-01T10:00:00Z"}
        """);
    assertEquals(300.5, TInvestMarketDataClient.parse(quote).price());
    ((com.fasterxml.jackson.databind.node.ObjectNode) quote).put("figi", "OTHER");
    assertThrows(IllegalStateException.class, () -> TInvestMarketDataClient.parse(quote));
  }
}
