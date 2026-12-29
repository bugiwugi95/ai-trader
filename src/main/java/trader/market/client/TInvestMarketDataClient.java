package trader.market.client;


import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import trader.client.TInvestClient;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Market;
import trader.market.client.SberMarket.*;
import trader.portfolio.repository.PortfolioRepository;

@Component
public final class TInvestMarketDataClient implements MarketDataProvider {
  private final TInvestClient client;
  private final TradingProperties properties;
  private final SberMarket book;
  private final PortfolioRepository portfolios;
  private final SberStream stream;
  private volatile boolean enabled;

  TInvestMarketDataClient(
      TInvestClient client,
      TradingProperties properties,
      SberMarket book,
      PortfolioRepository portfolios,
      SberStream stream) {
    this.client = client;
    this.properties = properties;
    this.book = book;
    this.portfolios = portfolios;
    this.stream = stream;
  }

  public Market market() {
    return Market.STOCK;
  }

  public Quote quote() {
    return book.current(Instant.now());
  }

  public SortedMap<Long, Double> candles(Instant now) {
    return book.closes(Frame.M15, now);
  }

  public boolean invalidatedAfter(Instant captured) {
    return book.invalidatedAfter(captured);
  }

  public boolean closed() {
    return !book.trading(Instant.now());
  }

  @Scheduled(fixedDelay = 10000)
  void refresh() {
    if (properties.demo() || !properties.markets().contains(Market.STOCK)) return;
    try {
      enabled =
          portfolios.ownsEngine()
              && (portfolios.running()
                  || portfolios.managedPosition(
                      properties.id(Market.STOCK, TradingProperties.Mode.MULTI_AGENT))
                  || properties.modes().stream()
                      .filter(
                          mode ->
                              mode != TradingProperties.Mode.MULTI_AGENT
                                  && !properties.external(Market.STOCK, mode))
                      .anyMatch(
                          mode ->
                              portfolios.load(properties.id(Market.STOCK, mode)).qty().signum()
                                  > 0));
      if (!enabled) {
        stream.close();
        book.status(false, Instant.now());
        return;
      }
      var status =
          client.stock(
              "MarketDataService/GetTradingStatus", Map.of("instrumentId", TInvestClient.FIGI));
      boolean trading =
          "SECURITY_TRADING_STATUS_NORMAL_TRADING".equals(status.required("tradingStatus").asText())
              && TInvestClient.FIGI.equals(status.required("figi").asText());
      book.status(trading, Instant.now());
      if (!trading) {
        stream.close();
        return;
      }
      stream.connect();
      if (!stream.fresh()) {
        var last =
            client
                .stock(
                    "MarketDataService/GetLastPrices",
                    Map.of("instrumentId", List.of(TInvestClient.FIGI)))
                .required("lastPrices")
                .required(0);
        book.price(parse(last), Instant.now());
      }
      book.current(Instant.now());
    } catch (RuntimeException e) {
      book.status(false, Instant.now());
      stream.close();
      book.disconnected();
    }
  }

  static Quote parse(JsonNode last) {
    if (!TInvestClient.FIGI.equals(last.required("figi").asText()))
      throw new IllegalStateException();
    return new Quote(price(last.required("price")), Instant.parse(last.required("time").asText()));
  }

  public static double price(JsonNode value) {
    long units = Long.parseLong(value.required("units").asText());
    int nano = Integer.parseInt(value.path("nano").asText("0"));
    if (units < 0 || nano < 0 || nano >= 1_000_000_000) throw new IllegalArgumentException();
    return units + nano / 1_000_000_000d;
  }

  @Scheduled(fixedDelay = 5000)
  void backfill() {
    if (!enabled || !book.trading(Instant.now())) return;
    for (var frame : Frame.values()) {
      Instant now = Instant.now();
      if (!book.due(frame, now)) continue;
      try {
        Instant from = Instant.ofEpochSecond(book.from(frame, now), now.getNano());
        var result =
            client.stock(
                "MarketDataService/GetCandles",
                Map.of(
                    "instrumentId",
                    TInvestClient.FIGI,
                    "interval",
                    frame.interval,
                    "from",
                    from.toString(),
                    "to",
                    now.toString()));
        List<Bar> bars = new ArrayList<>();
        for (var bar : result.required("candles")) {
          if (!bar.path("isComplete").asBoolean()) continue;
          if (bars.size() >= 2500) throw new IllegalStateException("Слишком много свечей");
          bars.add(
              new Bar(
                  Instant.parse(bar.required("time").asText()).getEpochSecond(),
                  price(bar.required("close")),
                  bar.required("volume").asLong(-1),
                  price(bar.required("high")),
                  price(bar.required("low"))));
        }
        book.merge(frame, bars, now);
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(getClass()).warn("event=backfill_failed frame={}", frame);
      }
    }
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!properties.demo() && properties.markets().contains(Market.STOCK))
      TradingProperties.secret("TINVEST_SANDBOX_TOKEN");
  }
}
