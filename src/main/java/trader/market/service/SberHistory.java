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

  public Dataset researchWindow(Instant now, Frame frame) throws IOException {
    var data = load(now, frame);
    var bars = data.bars();
    if (!data.source().equals("TINVEST:SBER") || bars.size() < 320) return data;
    // Each frame recurs once per rotation. A full rolling H1 window overlaps for
    // 90 days, longer than the 30-day evidence lifetime. Admission rechecks actual dates.
    long rotation = now.getEpochSecond() / 3600 / Frame.values().length;
    int half = bars.size() / 2;
    return new Dataset(data.source(), frame, rotation % 2 == 0
        ? bars.subList(0, half) : bars.subList(half, bars.size()));
  }

  private Dataset load(Instant now, Frame frame, int minutes) throws IOException {
    Instant end = Instant.ofEpochSecond(now.getEpochSecond() / frame.seconds() * frame.seconds());
    Instant from = end.minusSeconds(minutes * 60L);
    String stage = "cache";
    try {
      var bars = history.cached(frame, from, end);
      // TradingSchedules only covers today and the coming week. Page historical candles directly.
      stage = "candles";
      var page = Duration.ofDays(frame == Frame.M1 ? 1 : 7);
      var cachedStart = bars.isEmpty() ? end : bars.firstKey();
      var cachedEnd = bars.isEmpty() ? end : bars.lastKey().plusSeconds(frame.seconds());
      for (Instant right = end; right.isAfter(from); ) {
        var left = right.minus(page);
        if (left.isBefore(from)) left = from;
        if (right.isAfter(cachedEnd) || left.isBefore(cachedStart)
            || bars.subMap(left, true, right, false).isEmpty())
          fetch(frame, left, right, bars);
        while (bars.size() > 5000) bars.pollFirstEntry();
        if (bars.size() == 5000 && !bars.firstKey().isBefore(left)) break;
        right = left;
      }
      stage = "repair";
      // One bounded repair per gap, never interpolate a missing candle.
      int repairs = 0;
      for (var gap : gaps(bars.keySet(), frame).entrySet()) {
        if (++repairs > 5) break;
        fetch(frame, gap.getKey(), gap.getValue(), bars);
      }
      // Never join across an unresolved intraday gap. Prefer the newer run on a tie.
      var holes = gaps(bars.keySet(), frame);
      if (!holes.isEmpty()) {
        var all = List.copyOf(bars.values());
        int start = 0;
        List<Candle> best = List.of();
        for (int i = 1; i <= all.size(); i++) {
          if (i == all.size() || holes.containsKey(all.get(i - 1).start().plusSeconds(frame.seconds()))) {
            if (i - start >= best.size()) best = all.subList(start, i);
            start = i;
          }
        }
        if (best.size() < 160) throw new IOException("HISTORY_GAP");
        return new Dataset("TINVEST:SBER", frame, best.subList(Math.max(0, best.size() - 5000), best.size()));
      }
      while (bars.size() > 5000) bars.pollFirstEntry();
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

  static Map<Instant, Instant> gaps(Collection<Instant> times, Frame frame) {
    var gaps = new LinkedHashMap<Instant, Instant>();
    var zone = ZoneId.of("Europe/Moscow");
    Instant previous = null;
    for (var at : times) {
      if (previous != null) {
        var expected = previous.plusSeconds(frame.seconds());
        if (at.isAfter(expected)) {
          var before = expected.atZone(zone);
          var after = at.atZone(zone);
          boolean clearing = before.getHour() == 18 && before.getMinute() >= 40
              && after.getHour() == 19 && after.getMinute() == 0;
          if (previous.atZone(zone).toLocalDate().equals(after.toLocalDate()) && !clearing)
            gaps.put(expected, at);
        }
      }
      previous = at;
    }
    return gaps;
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
