package trader.market;

import trader.config.Options.Market;

public interface MarketDataProvider {
  Market market();

  java.util.SortedMap<Long, Double> candles(java.time.Instant now);
}
