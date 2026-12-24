package trader.market;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.client.TInvestClient;
import trader.config.*;
import trader.config.TradingProperties.Market;

@Component
public record TInvestMarketDataClient(TInvestClient client, TradingProperties properties)
    implements MarketDataProvider {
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

  @Override
  public boolean closed() {
    String status =
        client
            .stock("MarketDataService/GetTradingStatus", Map.of("instrumentId", TInvestClient.FIGI))
            .required("tradingStatus")
            .asText();
    return "SECURITY_TRADING_STATUS_NOT_AVAILABLE_FOR_TRADING".equals(status)
        || "SECURITY_TRADING_STATUS_SESSION_CLOSE".equals(status);
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!properties.demo() && properties.markets().contains(Market.STOCK)) {
      TradingProperties.secret("TINVEST_SANDBOX_TOKEN");
    }
  }
}
