package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.*;
import trader.config.TradingProperties.Market;

@Service
public record MarketDataService(List<MarketDataProvider> providers, TradingProperties properties) {
  public record MarketSnapshot(long time, TechnicalIndicators data, boolean closed) {
    public MarketSnapshot(long time, TechnicalIndicators data) {
      this(time, data, false);
    }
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
      return new MarketSnapshot(slot, TechnicalIndicators.of(prices, properties));
    }
    var provider = providers.stream().filter(p -> p.market() == m).findFirst().orElseThrow();
    var bars = provider.candles(now);
    if (bars.isEmpty() || bars.lastKey() > t - 900 || bars.lastKey() < t - 1860)
      return new MarketSnapshot(t, null, provider.closed());
    return new MarketSnapshot(
        bars.lastKey(), TechnicalIndicators.of(new ArrayList<>(bars.values()), properties));
  }
}
