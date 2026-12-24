package trader.market;

import static trader.config.Options.secret;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.Market;

@Component
public class Quotes {
  private final Web web;
  private final Options c;

  public Quotes(Web web, Options c) {
    this.web = web;
    this.c = c;
  }

  public record Snapshot(long time, Indicators data) {}

  public static final String FIGI = "BBG004730N88";

  public JsonNode stock(String method, Object body) {
    return web.request(
        "https://sandbox-invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1."
            + method,
        body,
        "Authorization",
        "Bearer " + secret("TINVEST_SANDBOX_TOKEN"));
  }

  public static double money(JsonNode n) {
    return n.required("units").asLong() + n.path("nano").asInt() / 1e9;
  }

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
    var bars = new TreeMap<Long, Double>();
    if (m == Market.STOCK) {
      var result =
          stock(
              "MarketDataService/GetCandles",
              Map.of(
                  "instrumentId",
                  FIGI,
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
              money(bar.required("close")));
    } else {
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
    }
    if (bars.isEmpty() || bars.lastKey() > t - 900 || bars.lastKey() < t - 1860)
      throw new IllegalStateException("Нет свежей свечи");
    return new Snapshot(bars.lastKey(), Indicators.of(new ArrayList<>(bars.values()), c));
  }
}
