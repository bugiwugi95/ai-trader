package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Market;

@Component
public record Quotes(List<MarketDataProvider> providers, Options c) {
  public record Snapshot(long time, Indicators data) {}

  public Snapshot read(Market m) {
    var now = Instant.now();
    long t = now.getEpochSecond();
    List<Double> prices = new ArrayList<>();
    if (c.demo()) {
      long slot = t / (60L * c.minutes());
      for (int i = 0; i < 90; i++)
        prices.add(
            (m == Market.STOCK ? 300 : 60000)
                * (1
                    + .045 * Math.sin((i + slot) % 32 * Math.PI / 16)
                    + .017 * (i % 2 == 0 ? 1 : -1)));
      return new Snapshot(slot, Indicators.of(prices, c));
    }
    var bars =
        providers.stream().filter(p -> p.market() == m).findFirst().orElseThrow().candles(now);
    if (bars.isEmpty() || bars.lastKey() > t - 900 || bars.lastKey() < t - 1860)
      throw new IllegalStateException("Нет свежей свечи");
    return new Snapshot(bars.lastKey(), Indicators.of(new ArrayList<>(bars.values()), c));
  }
}
