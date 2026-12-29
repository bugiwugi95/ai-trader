package trader.market.service;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.*;
import trader.config.TradingProperties.Market;
import trader.market.client.MarketDataProvider;
import trader.market.model.TechnicalIndicators;

@Service
public record MarketDataService(List<MarketDataProvider> providers, TradingProperties properties) {
  public record MarketSnapshot(
      long time,
      TechnicalIndicators data,
      boolean closed,
      List<Double> closes,
      UUID id,
      Instant captured) {
    public MarketSnapshot(
        long time, TechnicalIndicators data, boolean closed, List<Double> closes) {
      this(time, data, closed, closes, UUID.randomUUID(), Instant.now());
    }

    public Instant expires(boolean demo) {
      Instant deadline = captured.plusSeconds(120);
      Instant end = Instant.ofEpochSecond(time + 1800);
      return !demo && end.isBefore(deadline) ? end : deadline;
    }

    public MarketSnapshot {
      closes = List.copyOf(closes);
    }

    public MarketSnapshot(long time, TechnicalIndicators data, boolean closed) {
      this(time, data, closed, data == null ? List.of() : List.of(data.price()));
    }

    public MarketSnapshot(long time, TechnicalIndicators data) {
      this(time, data, false);
    }
  }

  public MarketDataProvider.Quote quote(Market market, MarketSnapshot snapshot) {
    if (properties.demo())
      return new MarketDataProvider.Quote(snapshot.data().price(), Instant.now());
    var provider = providers.stream().filter(p -> p.market() == market).findFirst().orElseThrow();
    var quote = provider.quote();
    if (snapshot.data() != null && provider.invalidatedAfter(snapshot.captured()))
      throw new IllegalStateException("Данные менялись после потери связи");
    return quote;
  }

  public MarketSnapshot read(Market m) {
    var now = Instant.now();
    long t = now.getEpochSecond();
    List<Double> prices = new ArrayList<>();
    if (properties.demo()) {
      long slot = t / (60L * properties.minutes());
      for (int i = 0; i < 90; i++)
        prices.add(
            (m == Market.STOCK ? 300 : 60000)
                * (1
                    + .045 * Math.sin((i + slot) % 32 * Math.PI / 16)
                    + .017 * (i % 2 == 0 ? 1 : -1)));
      return snapshot(slot, prices);
    }
    var provider = providers.stream().filter(p -> p.market() == m).findFirst().orElseThrow();
    var bars = provider.candles(now);
    if (bars.isEmpty() || bars.lastKey() > t - 900 || bars.lastKey() < t - 1860)
      return new MarketSnapshot(t, null, provider.closed());
    return snapshot(bars.lastKey(), new ArrayList<>(bars.values()));
  }

  private MarketSnapshot snapshot(long time, List<Double> prices) {
    var indicators = TechnicalIndicators.of(prices, properties);
    return new MarketSnapshot(
        time, indicators, false, prices.subList(Math.max(0, prices.size() - 8), prices.size()));
  }
}
