package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Market;

@Component
public record TInvestQuotes(TInvestClient client, Options c) implements MarketDataProvider {
  public Market market() {
    return Market.STOCK;
  }

  public SortedMap<Long, Double> candles(Instant now) {
    var bars = new TreeMap<Long, Double>();
    var result =
        client.stock(
            "MarketDataService/GetCandles",
            Map.of(
                "instrumentId",
                TInvestClient.FIGI,
                "interval",
                "CANDLE_INTERVAL_15_MIN",
                "from",
                now.minus(Duration.ofDays(7)).toString(),
                "to",
                now.toString()));
    for (var bar : result.required("candles"))
      if (bar.path("isComplete").asBoolean())
        bars.put(
            Instant.parse(bar.required("time").asText()).getEpochSecond(),
            TInvestClient.money(bar.required("close")).doubleValue());
    return bars;
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!c.demo() && c.markets().contains(Market.STOCK)) {
      Options.secret("TINVEST_SANDBOX_TOKEN");
    }
  }
}
