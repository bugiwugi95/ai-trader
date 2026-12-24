package trader.trading;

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
import trader.market.Quotes;
import trader.portfolio.Book.Fill;

@Component
public record Broker(Web web, Quotes quotes, Options c) {
  public Fill paper(Side side, double qty, double price) {
    double execution = price * (1 + (side == Side.BUY ? 1 : -1) * c.slippage());
    return new Fill(qty, execution, execution * qty * c.fee());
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
      throw new IllegalStateException();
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

  public void checkStock(Side side, double qty, double price) {
    var positions =
        quotes.stock(
            "SandboxService/GetSandboxPositions",
            Map.of("accountId", secret("TINVEST_ACCOUNT_ID")));
    if (positions.path("limitsLoadingInProgress").asBoolean()) throw new IllegalStateException();
    double rub = 0, shares = 0;
    for (var money : positions.path("money"))
      if ("rub".equalsIgnoreCase(money.path("currency").asText())) rub = Quotes.money(money);
    for (var security : positions.path("securities"))
      if (Quotes.FIGI.equals(security.path("figi").asText())) {
        if (security.path("blocked").asLong() != 0) throw new IllegalStateException();
        shares = security.required("balance").asLong();
      }
    if (side == Side.SELL
        ? shares < qty
        : shares != 0 || rub < price * qty * (1 + c.fee()) * (1 + c.slippage()))
      throw new IllegalStateException("Проверьте баланс песочницы");
  }

  public void submit(Market market, Side side, double qty, UUID key) {
    if (market == Market.STOCK) {
      quotes.stock(
          "SandboxService/PostSandboxOrder",
          Map.of(
              "accountId",
              secret("TINVEST_ACCOUNT_ID"),
              "orderId",
              key.toString(),
              "instrumentId",
              Quotes.FIGI,
              "quantity",
              Long.toString((long) (qty / market.step())),
              "direction",
              "ORDER_DIRECTION_" + side,
              "orderType",
              "ORDER_TYPE_MARKET"));
    } else {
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
  }

  // Не отправляем заново даже после таймаута. Пустой результат означает ожидание.
  public Optional<Fill> lookup(Market market, UUID id) {
    if (market == Market.STOCK) {
      var row =
          quotes.stock(
              "SandboxService/GetSandboxOrderState",
              Map.of(
                  "accountId",
                  secret("TINVEST_ACCOUNT_ID"),
                  "orderId",
                  id.toString(),
                  "orderIdType",
                  "ORDER_ID_TYPE_REQUEST"));
      String status = row.required("executionReportStatus").asText();
      if (!Set.of(
              "EXECUTION_REPORT_STATUS_FILL",
              "EXECUTION_REPORT_STATUS_CANCELLED",
              "EXECUTION_REPORT_STATUS_REJECTED")
          .contains(status)) return Optional.empty();
      double q = Long.parseLong(row.required("lotsExecuted").asText()) * market.step();
      if (q == 0 && status.endsWith("FILL")) throw new IllegalStateException();
      return Optional.of(
          q == 0
              ? new Fill(0, 0, 0)
              : new Fill(
                  q,
                  Quotes.money(row.required("averagePositionPrice")),
                  Quotes.money(row.required("executedCommission"))));
    }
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
    double price = Double.parseDouble(row.required("avgPrice").asText());
    var fees = row.required("cumFeeDetail");
    if (!fees.isObject() || fees.size() != 1) throw new IllegalStateException();
    if (fees.has("BTC")) {
      double btc = Double.parseDouble(fees.get("BTC").asText());
      return Optional.of(new Fill(q - btc, price, btc * price));
    }
    return Optional.of(new Fill(q, price, Double.parseDouble(fees.required("USDT").asText())));
  }
}
