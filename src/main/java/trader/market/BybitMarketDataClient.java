package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.client.JsonHttpClient;
import trader.config.*;
import trader.config.TradingProperties.Market;

@Component
public record BybitMarketDataClient(JsonHttpClient httpClient, TradingProperties properties)
    implements MarketDataProvider {
  public Market market() {
    return Market.CRYPTO;
  }

  public SortedMap<Long, Double> candles(Instant now) {
    var bars = new TreeMap<Long, Double>();
    long t = now.getEpochSecond();
    String host = properties.cryptoTestnet() ? "api-testnet.bybit.com" : "api.bybit.com";
    var result =
        httpClient.request(
            "https://"
                + host
                + "/v5/market/kline?category=spot&symbol=BTCUSDT&interval=15&limit=100",
            null);
    if (result.required("retCode").asInt(-1) != 0) throw new IllegalStateException();
    for (var bar : result.required("result").required("list")) {
      long start = bar.required(0).asLong() / 1000;
      if (start + 900 <= t) bars.put(start, bar.required(4).asDouble());
    }
    return bars;
  }
}
