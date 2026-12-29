package trader.market;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import trader.client.TInvestClient;
import trader.market.SberMarket.Frame;
import trader.research.Backtester.*;

import static trader.market.TInvestMarketDataClient.price;

@Component
public record SberHistory(TInvestClient client, @Value("${shadow.csv:}") String file) {
  public Dataset load(Instant now) throws IOException {
    return load(now,Frame.M1);
  }

  public Dataset load(Instant now, Frame frame) throws IOException {
    if (frame!=Frame.M1 && frame!=Frame.M5) throw new IllegalArgumentException();
    int count = frame==Frame.M1 ? 180 : 160;
    Instant end = Instant.ofEpochSecond(now.getEpochSecond()/frame.seconds()*frame.seconds());
    Instant from = end.minusSeconds((long)count * frame.seconds());
    try {
      var response = client.stock("MarketDataService/GetCandles", Map.of(
          "instrumentId", TInvestClient.FIGI, "interval", frame.interval,
          "from", from.toString(), "to", end.toString()));
      var bars = new ArrayList<Candle>();
      for (var b : response.required("candles")) {
        if (!b.path("isComplete").isBoolean() || !b.get("isComplete").booleanValue()) continue;
        if (bars.size() >= count) throw new IllegalArgumentException();
        bars.add(new Candle(Instant.parse(b.required("time").asText()), price(b.required("open")),
            price(b.required("high")), price(b.required("low")), price(b.required("close")),
            Long.parseLong(b.required("volume").asText())));
      }
      var data = checked("TINVEST:SBER", bars, now, frame);
      if (bars.size() != count || !bars.getFirst().start().equals(from)) throw new IllegalArgumentException();
      return data;
    } catch (RuntimeException unavailable) {
      if (file.isBlank()) throw new IOException("Нет полной истории SBER");
      return csv(Path.of(file), now);
    }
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
        bars.add(new Candle(Instant.parse(c[0]), Double.parseDouble(c[1]), Double.parseDouble(c[2]),
            Double.parseDouble(c[3]), Double.parseDouble(c[4]), Long.parseLong(c[5])));
      }
      return checked("LOCAL:UNVERIFIED", bars, now);
    }
  }

  static Dataset checked(String source, List<Candle> bars, Instant now) {
    return checked(source,bars,now,Frame.M1);
  }

  private static Dataset checked(String source, List<Candle> bars, Instant now, Frame frame) {
    if (bars.size() < 160 || bars.size() > 1000) throw new IllegalArgumentException();
    var next = bars.getFirst().start();
    if (next.getNano() != 0 || next.getEpochSecond() % frame.seconds() != 0) throw new IllegalArgumentException();
    for (var bar : bars) {
      if (!next.equals(bar.start())) throw new IllegalArgumentException();
      next = next.plusSeconds(frame.seconds());
    }
    if (next.isAfter(now)) throw new IllegalArgumentException();
    return new Dataset(source, frame, bars);
  }
}
