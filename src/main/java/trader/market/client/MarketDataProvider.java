package trader.market.client;

import trader.config.TradingProperties.Market;

public interface MarketDataProvider {
  Market market();

  record Quote(double price, java.time.Instant at) {
    public Quote {
      if (!Double.isFinite(price) || price <= 0 || at == null) throw new IllegalArgumentException();
    }

    public java.time.Instant expires() {
      var now = java.time.Instant.now();
      if (at.isAfter(now.plusSeconds(5)) || !at.plusSeconds(60).isAfter(now))
        throw new IllegalStateException("Нет свежей цены");
      return at.plusSeconds(60);
    }
  }

  Quote quote();

  default boolean invalidatedAfter(java.time.Instant captured) {
    return false;
  }

  default boolean closed() {
    return false;
  }

  java.util.SortedMap<Long, Double> candles(java.time.Instant now);
}
