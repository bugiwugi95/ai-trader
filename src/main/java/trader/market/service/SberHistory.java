package trader.market.service;

import static trader.market.client.TInvestMarketDataClient.price;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import trader.client.TInvestClient;
import trader.market.client.SberMarket.Frame;
import trader.market.repository.HistoryRepository;
import trader.research.service.Backtester.*;

@Component
public record SberHistory(
    TInvestClient client, @Value("${shadow.csv:}") String file, HistoryRepository history) {
  public SberHistory(TInvestClient client, String file, JdbcTemplate db, ObjectMapper mapper) {
    this(client, file, new HistoryRepository(db, mapper));
  }

  @org.springframework.beans.factory.annotation.Autowired
  public SberHistory {}

  SberHistory(TInvestClient client, String file) {
    this(client, file, null, null);
  }

  public Dataset load(Instant now) throws IOException {
    return load(now, Frame.M1, 180);
  }

  public Dataset load(Instant now, Frame frame) throws IOException {
    int days =
        switch (frame) {
          case M1 -> 5;
          case M5 -> 21;
          case M15 -> 56;
          case H1 -> 90;
        };
    return load(now, frame, days * 1440);
  }

  private Dataset load(Instant now, Frame frame, int minutes) throws IOException {
    Instant end = Instant.ofEpochSecond(now.getEpochSecond() / frame.seconds() * frame.seconds());
    Instant from = end.minusSeconds(minutes * 60L);
    String stage = "cache";
    try {
      var bars = history.cached(frame, from, end);
      List<Session> sessions;
      try {
        sessions = schedule(from, end);
      } catch (RuntimeException unavailable) {
        logFailure("schedule", frame, unavailable);
        // Without a calendar only a strictly continuous window ending at the cutoff is verifiable.
        var left = end.minusSeconds(160L * frame.seconds());
        if (left.isBefore(from)) throw new IOException("HISTORY_SOURCE", unavailable);
        stage = "continuous";
        var recent = bars.tailMap(left, true);
        if (recent.size() < 160) fetch(frame, left, end, bars);
        if (recent.size() != 160) throw new IOException("HISTORY_SOURCE", unavailable);
        var expected = left;
        for (var bar : recent.values()) {
          if (!bar.start().equals(expected)) throw new IOException("HISTORY_GAP");
          expected = expected.plusSeconds(frame.seconds());
        }
        return new Dataset("TINVEST:SBER", frame, List.copyOf(recent.values()));
      }
      stage = "candles";
      int pageDays = frame == Frame.M1 ? 1 : 7;
      for (Instant right = end; right.isAfter(from); ) {
        var left = right.minus(Duration.ofDays(pageDays));
        if (left.isBefore(from)) left = from;
        // The schedule, not a missing quote, determines which buckets need repair.
        var missing = missing(bars, frame, left, right, sessions);
        if (!missing.isEmpty()) {
          fetch(frame, left, right, bars);
          missing = missing(bars, frame, left, right, sessions);
          if (!missing.isEmpty()) {
            stage = "repair";
            fetch(frame, missing.getFirst(), missing.getLast().plusSeconds(frame.seconds()), bars);
            stage = "candles";
          }
          if (!missing(bars, frame, left, right, sessions).isEmpty())
            throw new IOException("HISTORY_GAP");
        }
        right = left;
        while (bars.size() > 5000) bars.pollFirstEntry();
        if (bars.size() == 5000 && !bars.firstKey().isBefore(left)) break;
      }
      if (bars.size() < 160) throw new IOException("HISTORY_SHORT");
      return new Dataset("TINVEST:SBER", frame, List.copyOf(bars.values()));
    } catch (IOException | RuntimeException unavailable) {
      logFailure(stage, frame, unavailable);
      if (file.isBlank()) {
        if (unavailable instanceof IOException failure) throw failure;
        throw new IOException("HISTORY_SOURCE", unavailable);
      }
      return csv(Path.of(file), now);
    }
  }

  private static void logFailure(String stage, Frame frame, Exception error) {
    Throwable root = error;
    while (root.getCause() != null) root = root.getCause();
    String message = String.valueOf(error.getMessage());
    String code = message.matches("HTTP [0-9]{3}|HISTORY_(SHORT|GAP|SOURCE)") ? message : "-";
    org.slf4j.LoggerFactory.getLogger(SberHistory.class).warn(
        "event=history_failed stage={} frame={} cause={} code={}",
        stage, frame, root.getClass().getSimpleName(), code);
  }

  record Session(Instant start, Instant end, Instant pause, Instant resume) {
    boolean contains(Instant t, int seconds) {
      return !t.isBefore(start)
          && !t.plusSeconds(seconds).isAfter(end)
          && (pause == null || !t.plusSeconds(seconds).isAfter(pause) || !t.isBefore(resume));
    }
  }

  static List<Instant> missing(
      Map<Instant, Candle> bars, Frame frame, Instant from, Instant end, List<Session> sessions) {
    var gaps = new ArrayList<Instant>();
    for (var t = from; t.isBefore(end); t = t.plusSeconds(frame.seconds())) {
      if (bars.containsKey(t)) continue;
      for (var s : sessions)
        if (s.contains(t, frame.seconds())) {
          gaps.add(t);
          break;
        }
    }
    return gaps;
  }

  private List<Session> schedule(Instant from, Instant end) {
    var result = new ArrayList<Session>();
    for (Instant left = from; left.isBefore(end); ) {
      var right = left.plus(Duration.ofDays(7));
      if (right.isAfter(end)) right = end;
      var response =
          client.stock(
              "InstrumentsService/TradingSchedules",
              Map.of("exchange", "MOEX", "from", left.toString(), "to", right.toString()));
      var exchange = response.required("exchanges").valueStream()
          .filter(e -> "MOEX".equals(e.path("exchange").asText()))
          .findFirst().orElseThrow();
      for (var day : exchange.required("days")) {
        // Protobuf JSON may omit the default false on non-trading days.
        if (!day.has("isTradingDay") && day.has("date") && !day.hasNonNull("startTime")) continue;
        if (!day.required("isTradingDay").isBoolean()) throw new IllegalStateException();
        if (!day.get("isTradingDay").booleanValue()) continue;
        var pause = time(day, "clearingStartTime");
        var resume = time(day, "clearingEndTime");
        if ((pause == null) != (resume == null)) throw new IllegalStateException();
        var startTime = Instant.parse(day.required("startTime").asText());
        var endTime = Instant.parse(day.required("endTime").asText());
        var auctionEnd = time(day, "openingAuctionEndTime");
        var auctionStart = time(day, "closingAuctionStartTime");
        if (auctionEnd != null && auctionEnd.isAfter(startTime)) startTime = auctionEnd;
        if (auctionStart != null && auctionStart.isAfter(startTime) && auctionStart.isBefore(endTime))
          endTime = auctionStart;
        if (!startTime.isBefore(endTime)) throw new IllegalStateException();
        result.add(new Session(startTime, endTime, pause, resume));
        for (String prefix : List.of("premarket", "evening")) {
          var start = time(day, prefix + "StartTime");
          var finish = time(day, prefix + "EndTime");
          if (start != null && finish != null) result.add(new Session(start, finish, null, null));
        }
      }
      left = right;
    }
    if (result.isEmpty()) throw new IllegalStateException();
    return result;
  }

  private static Instant time(JsonNode n, String key) {
    return n.hasNonNull(key) ? Instant.parse(n.get(key).asText()) : null;
  }

  private void fetch(Frame frame, Instant from, Instant end, Map<Instant, Candle> bars) {
    var response =
        client.stock(
            "MarketDataService/GetCandles",
            Map.of(
                "instrumentId",
                TInvestClient.FIGI,
                "interval",
                frame.interval(),
                "from",
                from.toString(),
                "to",
                end.toString(),
                "limit",
                2400));
    var fresh = new ArrayList<Candle>();
    var batch = response.required("candles");
    if (!batch.isArray() || batch.size() > 2500) throw new IllegalStateException();
    for (var b : batch) {
      if (!b.path("isComplete").booleanValue()) continue;
      var at = Instant.parse(b.required("time").asText());
      if (at.equals(end)) continue;
      if (at.isBefore(from)
          || at.isAfter(end)
          || at.getNano() != 0
          || at.getEpochSecond() % frame.seconds() != 0) throw new IllegalStateException();
      var candle =
          new Candle(
              at,
              price(b.required("open")),
              price(b.required("high")),
              price(b.required("low")),
              price(b.required("close")),
              Long.parseLong(b.required("volume").asText()));
      var previous = bars.putIfAbsent(at, candle);
      if (previous == null) fresh.add(candle);
      else if (!previous.equals(candle)) throw new IllegalStateException();
    }
    history.save(frame, fresh);
  }

  static Dataset csv(Path path, Instant now) throws IOException {
    try (var in = Files.newInputStream(path)) {
      byte[] bytes = in.readNBytes(262145);
      if (bytes.length > 262144) throw new IOException("CSV > 256 KiB");
      var lines = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).lines().toList();
      if (lines.isEmpty() || !lines.getFirst().equals("SBER_M1_UTC,open,high,low,close,volume"))
        throw new IOException("Формат CSV");
      var bars = new ArrayList<Candle>();
      for (var line : lines.subList(1, lines.size())) {
        var c = line.split(",", -1);
        if (c.length != 6 || !c[0].endsWith("Z")) throw new IOException("UTC");
        bars.add(
            new Candle(
                Instant.parse(c[0]),
                Double.parseDouble(c[1]),
                Double.parseDouble(c[2]),
                Double.parseDouble(c[3]),
                Double.parseDouble(c[4]),
                Long.parseLong(c[5])));
      }
      return checked("LOCAL:UNVERIFIED", bars, now);
    }
  }

  static Dataset checked(String source, List<Candle> bars, Instant now) {
    return checked(source, bars, now, Frame.M1);
  }

  private static Dataset checked(String source, List<Candle> bars, Instant now, Frame frame) {
    if (bars.size() < 160 || bars.size() > 5000) throw new IllegalArgumentException();
    var next = bars.getFirst().start();
    if (next.getNano() != 0 || next.getEpochSecond() % frame.seconds() != 0)
      throw new IllegalArgumentException();
    for (var bar : bars) {
      if (bar.start().getNano() != 0 || bar.start().getEpochSecond() % frame.seconds() != 0)
        throw new IllegalArgumentException();
      if (!next.equals(bar.start())) {
        var zone = ZoneId.of("Europe/Moscow");
        var before = next.atZone(zone);
        var after = bar.start().atZone(zone);
        boolean clearing =
            before.getHour() == 18
                && before.getMinute() >= 40
                && after.getHour() == 19
                && after.getMinute() == 0;
        if (before.toLocalDate().equals(after.toLocalDate()) && !clearing)
          throw new IllegalArgumentException();
      }
      next = bar.start().plusSeconds(frame.seconds());
    }
    if (next.isAfter(now)) throw new IllegalArgumentException();
    return new Dataset(source, frame, bars);
  }
}
