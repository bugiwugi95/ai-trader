package trader.broker;

import static java.nio.charset.StandardCharsets.UTF_8;
import static trader.config.Options.secret;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.*;
import trader.portfolio.Book.Fill;

@Component
public record BybitBroker(Web web, Options c) implements Broker {
  public Market market() {
    return Market.CRYPTO;
  }

  private JsonNode bybit(String path, String query, String body) {
    String key = secret("BYBIT_TESTNET_API_KEY");
    String timestamp = Long.toString(System.currentTimeMillis());
    String sign;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret("BYBIT_TESTNET_API_SECRET").getBytes(UTF_8), "HmacSHA256"));
      sign =
          HexFormat.of()
              .formatHex(
                  mac.doFinal(
                      (timestamp + key + "5000" + (body == null ? query : body)).getBytes(UTF_8)));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("Ошибка подписи Bybit", e);
    }
    var result =
        web.request(
            "https://api-testnet.bybit.com/v5/order/" + path + (query.isEmpty() ? "" : "?" + query),
            body,
            "X-BAPI-API-KEY",
            key,
            "X-BAPI-TIMESTAMP",
            timestamp,
            "X-BAPI-RECV-WINDOW",
            "5000",
            "X-BAPI-SIGN",
            sign,
            "Content-Type",
            "application/json");
    if (result.required("retCode").asInt(-1) != 0) throw new IllegalStateException();
    return result.required("result");
  }

  public void submit(Side side, double qty, UUID key) {
    bybit(
        "create",
        "",
        web.json(
            Map.of(
                "category",
                "spot",
                "symbol",
                "BTCUSDT",
                "side",
                side == Side.BUY ? "Buy" : "Sell",
                "orderType",
                "Market",
                "qty",
                BigDecimal.valueOf(qty).setScale(6, RoundingMode.DOWN).toPlainString(),
                "marketUnit",
                "baseCoin",
                "isLeverage",
                0,
                "orderLinkId",
                key.toString())));
  }

  public Optional<Fill> lookup(UUID id) {
    var rows =
        bybit("realtime", "category=spot&orderLinkId=" + id + "&symbol=BTCUSDT", null)
            .required("list");
    if (rows.isEmpty()) return Optional.empty();
    var row = rows.required(0);
    if (!id.toString().equals(row.required("orderLinkId").asText()))
      throw new IllegalArgumentException();
    if (!Set.of("Filled", "Cancelled", "Rejected", "PartiallyFilledCanceled")
        .contains(row.required("orderStatus").asText())) return Optional.empty();
    double q = Double.parseDouble(row.required("cumExecQty").asText());
    if (q == 0 && "Filled".equals(row.path("orderStatus").asText()))
      throw new IllegalStateException();
    if (q == 0) return Optional.of(new Fill(0, 0, 0));
    var price = new BigDecimal(row.required("avgPrice").asText());
    var fees = row.required("cumFeeDetail");
    if (!fees.isObject() || fees.size() != 1) throw new IllegalStateException();
    if (fees.has("BTC")) {
      var btc = new BigDecimal(fees.get("BTC").asText());
      return Optional.of(
          new Fill(BigDecimal.valueOf(q).subtract(btc).doubleValue(), price, btc.multiply(price)));
    }
    return Optional.of(new Fill(q, price, new BigDecimal(fees.required("USDT").asText())));
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!c.demo() && c.markets().contains(Market.CRYPTO) && c.cryptoTestnet()) {
      Options.secret("BYBIT_TESTNET_API_KEY");
      Options.secret("BYBIT_TESTNET_API_SECRET");
    }
  }
}
