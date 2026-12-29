package trader.broker.client;

import static trader.config.TradingProperties.secret;

import java.math.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.client.TInvestClient;
import trader.config.*;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio.OrderFill;

@Component
public record TInvestBroker(TInvestClient client, TradingProperties properties) implements Broker {
  public Market market() {
    return Market.STOCK;
  }

  public void check(Side side, double qty, BigDecimal price) {
    var positions =
        client.stock(
            "SandboxService/GetSandboxPositions",
            Map.of("accountId", secret("TINVEST_ACCOUNT_ID")));
    if (positions.path("limitsLoadingInProgress").asBoolean()) throw new IllegalStateException();
    BigDecimal rub = BigDecimal.ZERO;
    double shares = 0;
    for (var money : positions.path("money"))
      if ("rub".equalsIgnoreCase(money.path("currency").asText())) rub = TInvestClient.money(money);
    for (var security : positions.path("securities"))
      if (TInvestClient.FIGI.equals(security.path("figi").asText())) {
        if (security.path("blocked").asLong() != 0) throw new IllegalStateException();
        shares = security.required("balance").asLong();
      }
    if (side == Side.SELL
        ? shares < qty
        : shares != 0
            || rub.compareTo(
                    price
                        .multiply(BigDecimal.valueOf(qty))
                        .multiply(BigDecimal.ONE.add(BigDecimal.valueOf(properties.fee())))
                        .multiply(BigDecimal.ONE.add(BigDecimal.valueOf(properties.slippage()))))
                < 0) throw new IllegalStateException("Проверьте баланс песочницы");
  }

  public void submit(Side side, double qty, UUID key) {
    client.stock(
        "SandboxService/PostSandboxOrder",
        Map.of(
            "accountId",
            secret("TINVEST_ACCOUNT_ID"),
            "orderId",
            key.toString(),
            "instrumentId",
            TInvestClient.FIGI,
            "quantity",
            Long.toString((long) (qty / market().step())),
            "direction",
            "ORDER_DIRECTION_" + side,
            "orderType",
            "ORDER_TYPE_MARKET"));
  }

  public Optional<OrderFill> lookup(UUID id) {
    var row =
        client.stock(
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
    double q = Long.parseLong(row.required("lotsExecuted").asText()) * market().step();
    if (q == 0 && status.endsWith("FILL")) throw new IllegalStateException();
    return Optional.of(
        q == 0
            ? new OrderFill(0, 0, 0)
            : new OrderFill(
                q,
                TInvestClient.money(row.required("averagePositionPrice")),
                TInvestClient.money(row.required("executedCommission"))));
  }

  @jakarta.annotation.PostConstruct
  void validateCredentials() {
    if (!properties.demo()
        && properties.markets().contains(Market.STOCK)
        && properties.stockSandbox()) {
      TradingProperties.secret("TINVEST_ACCOUNT_ID");
    }
  }
}
