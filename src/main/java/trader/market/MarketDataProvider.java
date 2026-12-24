package trader.market;

import trader.config.TradingProperties.Market;

public interface MarketDataProvider {
  Market market();

  java.util.SortedMap<Long, Double> candles(java.time.Instant now);
}
