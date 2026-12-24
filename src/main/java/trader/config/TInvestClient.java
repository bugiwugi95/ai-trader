package trader.config;

import static trader.config.Options.secret;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public record TInvestClient(Web web) {
  public static final String FIGI = "BBG004730N88";

  public JsonNode stock(String method, Object body) {
    return web.request(
        "https://sandbox-invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1."
            + method,
        body,
        "Authorization",
        "Bearer " + secret("TINVEST_SANDBOX_TOKEN"));
  }

  public static BigDecimal money(JsonNode n) {
    return BigDecimal.valueOf(n.required("units").asLong())
        .add(BigDecimal.valueOf(n.path("nano").asInt(), 9));
  }
}
