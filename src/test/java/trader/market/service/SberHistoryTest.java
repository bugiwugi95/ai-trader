package trader.market.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import trader.client.TInvestClient;
import trader.market.client.SberMarket;
import trader.research.service.Backtester.Candle;

class SberHistoryTest {
  @Test
  void importsCompleteOfficialResponseWithNoNetwork() throws Exception {
    var api = mock(TInvestClient.class);
    var response = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    var candles = response.putArray("candles");
    for (int i = 0; i < 180; i++) {
      var bar =
          candles
              .addObject()
              .put("isComplete", true)
              .put("time", Instant.ofEpochSecond(i * 60L).toString())
              .put("volume", "10");
      for (String column : List.of("open", "high", "low", "close"))
        bar.putObject(column).put("units", "300");
    }
    when(api.stock(eq("MarketDataService/GetCandles"), any())).thenAnswer(call -> {
      Map<String, String> request = call.getArgument(1);
      if (Instant.parse(request.get("from")).isAfter(Instant.EPOCH)
          || !Instant.parse(request.get("to")).isAfter(Instant.EPOCH))
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"candles\":[]}");
      return response;
    });
    var history = new SberHistory(api, "");
    var end = Instant.ofEpochSecond(181 * 60L);
    var data = history.load(end, SberMarket.Frame.M1);
    assertEquals(180, data.bars().size());
    assertEquals("TINVEST:SBER", data.source());
    candles.remove(5);
    var continuous = history.load(end, SberMarket.Frame.M1);
    assertEquals(174, continuous.bars().size());
    assertEquals(Instant.ofEpochSecond(360), continuous.bars().getFirst().start());
    candles.remove(42);
    assertEquals("HISTORY_GAP", assertThrows(java.io.IOException.class,
        () -> history.load(end, SberMarket.Frame.M1)).getMessage());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(SberMarket.Frame.class)
  void proRequestsBoundedPagesAndOnlyClosedCandles(SberMarket.Frame frame) throws Exception {
    var api = mock(TInvestClient.class);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var end = Instant.parse("2026-03-16T12:00:00Z");
    var start = end.minusSeconds(160L * frame.seconds());
    when(api.stock(eq("MarketDataService/GetCandles"), any())).thenAnswer(call -> {
      Map<String, Object> request = call.getArgument(1);
      assertEquals(TInvestClient.FIGI, request.get("instrumentId"));
      assertEquals(frame.interval(), request.get("interval"));
      var from = Instant.parse(request.get("from").toString());
      var to = Instant.parse(request.get("to").toString());
      assertFalse(to.isAfter(end));
      assertTrue(Duration.between(from, to).toSeconds() / frame.seconds() <= 2400);
      var response = mapper.createObjectNode();
      var candles = response.putArray("candles");
      for (var t = start; t.isBefore(end); t = t.plusSeconds(frame.seconds())) {
        if (t.isBefore(from) || !t.isBefore(to)) continue;
        var bar = candles.addObject().put("isComplete", true).put("time", t.toString())
            .put("volume", "10");
        for (String column : List.of("open", "high", "low", "close"))
          bar.putObject(column).put("units", "300");
      }
      candles.addObject().put("isComplete", false).put("time", end.toString());
      return response;
    });
    var data = new SberHistory(api, "").load(end.plusSeconds(5), frame);
    assertEquals(160, data.bars().size());
    assertEquals(end.minusSeconds(frame.seconds()), data.bars().getLast().start());
    verify(api, never()).stock(eq("InstrumentsService/TradingSchedules"), any());
    doReturn(mapper.readTree("{\"candles\":[]}")).when(api).stock(eq("MarketDataService/GetCandles"), any());
    assertThrows(java.io.IOException.class, () -> new SberHistory(api, "").load(end, frame));
  }

  @Test
  void ignoresClosedSessionsButFindsHolesWithinTradingHours() {
    var t = Instant.EPOCH;
    assertEquals(Map.of(t.plusSeconds(60), t.plusSeconds(120)),
        SberHistory.gaps(List.of(t, t.plusSeconds(120), t.plusSeconds(86400)), SberMarket.Frame.M1));
  }

  @Test
  void hourlyHistorySpansNightsAndWeekendsWithoutCalendar() throws Exception {
    var api = mock(TInvestClient.class);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var end = Instant.parse("2026-03-16T12:00:00Z");
    when(api.stock(eq("MarketDataService/GetCandles"), any())).thenAnswer(call -> {
      Map<String, String> request = call.getArgument(1);
      var from = Instant.parse(request.get("from"));
      var to = Instant.parse(request.get("to"));
      var result = mapper.createObjectNode();
      var candles = result.putArray("candles");
      for (var t = from; t.isBefore(to); t = t.plusSeconds(3600)) {
        var utc = t.atZone(ZoneOffset.UTC);
        if (utc.getDayOfWeek().getValue() > 5 || utc.getHour() < 7 || utc.getHour() >= 21) continue;
        var bar = candles.addObject().put("isComplete", true).put("time", t.toString())
            .put("volume", "10");
        for (var name : List.of("open", "high", "low", "close"))
          bar.putObject(name).put("units", "300");
      }
      return result;
    });
    var history = new SberHistory(api, "");
    var data = history.load(end, SberMarket.Frame.H1);
    var older = history.researchWindow(end.minus(Duration.ofHours(4)), SberMarket.Frame.H1);
    var newer = history.researchWindow(end, SberMarket.Frame.H1);
    assertTrue(older.bars().size() >= 160 && newer.bars().size() >= 160);
    assertTrue(older.bars().getLast().start().isBefore(newer.bars().getFirst().start()));
    assertTrue(data.bars().size() > 160);
    assertEquals(end.minusSeconds(3600), data.bars().getLast().start());
    verify(api, never()).stock(eq("InstrumentsService/TradingSchedules"), any());
  }

  @Test
  void rejectsMissingDuplicateAndFuture() {
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 180; i++)
      bars.add(new Candle(Instant.ofEpochSecond(i * 60L), 1, 2, 1, 1, 0));
    assertThrows(
        IllegalArgumentException.class, () -> SberHistory.checked("test", bars, Instant.EPOCH));
    var last = bars.remove(56);
    assertThrows(
        IllegalArgumentException.class, () -> SberHistory.checked("test", bars, Instant.now()));
    bars.add(56, last);
    bars.add(56, last);
    assertThrows(
        IllegalArgumentException.class, () -> SberHistory.checked("test", bars, Instant.now()));
  }

  @Test
  void fallbackNeverClaimsOfficialProvenance(@TempDir Path dir) throws Exception {
    var text = new StringBuilder("SBER_M1_UTC,open,high,low,close,volume\n");
    for (int i = 0; i < 160; i++)
      text.append(Instant.ofEpochSecond(i * 60L)).append(",1,2,1,2,10\n");
    var file = Files.writeString(dir.resolve("history.csv"), text);
    var history = new SberHistory(mock(TInvestClient.class), file.toString());
    assertEquals("LOCAL:UNVERIFIED", history.load(Instant.now()).source());
    Files.writeString(file, text.toString().replace("Z,", ","));
    assertThrows(java.io.IOException.class, () -> history.load(Instant.now()));
  }
}
