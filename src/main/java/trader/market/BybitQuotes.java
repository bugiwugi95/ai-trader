package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Market;

@Component
public record BybitQuotes(Web web, Options c) implements MarketDataProvider {
  public Market market() {
    return Market.CRYPTO;
  }

  public SortedMap<Long, Double> candles(Instant now) {
    var bars = new TreeMap<Long, Double>();
    long t = now.getEpochSecond();
    String host = c.cryptoTestnet() ? "api-testnet.bybit.com" : "api.bybit.com";
    var result =
        web.request(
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
