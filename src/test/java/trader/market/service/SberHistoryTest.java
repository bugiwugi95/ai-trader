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
    var schedule = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    schedule
        .putArray("exchanges")
        .addObject()
        .put("exchange", "MOEX")
        .putArray("days")
        .addObject()
        .put("isTradingDay", true)
        .put("startTime", Instant.EPOCH.toString())
        .put("endTime", Instant.ofEpochSecond(180 * 60L).toString());
    ((com.fasterxml.jackson.databind.node.ArrayNode) schedule.at("/exchanges/0/days"))
        .addObject().put("date", "1969-12-31T00:00:00Z");
    var day = (com.fasterxml.jackson.databind.node.ObjectNode) schedule.at("/exchanges/0/days/0");
    day.put("premarketStartTime", Instant.EPOCH.toString())
        .put("premarketEndTime", Instant.ofEpochSecond(3600).toString())
        .put("startTime", Instant.ofEpochSecond(3600).toString())
        .put("closingAuctionStartTime", Instant.ofEpochSecond(180 * 60L).toString())
        .put("endTime", Instant.ofEpochSecond(181 * 60L).toString());
    when(api.stock(eq("InstrumentsService/TradingSchedules"), any())).thenReturn(schedule);
    when(api.stock(eq("MarketDataService/GetCandles"), any())).thenReturn(response);
    var history = new SberHistory(api, "");
    var end = Instant.ofEpochSecond(181 * 60L);
    var data = history.load(end, SberMarket.Frame.M1);
    assertEquals(180, data.bars().size());
    assertEquals("TINVEST:SBER", data.source());
    candles.remove(0);
    assertThrows(java.io.IOException.class, () -> history.load(end, SberMarket.Frame.M1));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(SberMarket.Frame.class)
  void proRequestsBoundedPagesAndOnlyClosedCandles(SberMarket.Frame frame) throws Exception {
    var api = mock(TInvestClient.class);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var end = Instant.parse("2026-03-16T12:00:00Z");
    var start = end.minusSeconds(160L * frame.seconds());
    var schedule = mapper.createObjectNode();
    schedule.putArray("exchanges").addObject().put("exchange", "MOEX")
        .putArray("days").addObject().put("isTradingDay", true)
        .put("startTime", start.toString()).put("endTime", end.toString());
    when(api.stock(eq("InstrumentsService/TradingSchedules"), any())).thenReturn(schedule);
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
    when(api.stock(eq("InstrumentsService/TradingSchedules"), any()))
        .thenThrow(new IllegalStateException("HTTP 503"));
    assertEquals(data, new SberHistory(api, "").load(end, frame));
    doReturn(mapper.readTree("{\"candles\":[]}")).when(api).stock(eq("MarketDataService/GetCandles"), any());
    assertThrows(java.io.IOException.class, () -> new SberHistory(api, "").load(end, frame));
  }

  @Test
  void ignoresClosedSessionsButFindsHolesWithinTradingHours() {
    var t = Instant.EPOCH;
    var sessions =
        List.of(
            new SberHistory.Session(t, t.plusSeconds(300), t.plusSeconds(60), t.plusSeconds(180)),
            new SberHistory.Session(t.plusSeconds(86400), t.plusSeconds(86520), null, null));
    assertEquals(
        List.of(
            t, t.plusSeconds(180), t.plusSeconds(240), t.plusSeconds(86400), t.plusSeconds(86460)),
        SberHistory.missing(Map.of(), SberMarket.Frame.M1, t, t.plusSeconds(86520), sessions));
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
