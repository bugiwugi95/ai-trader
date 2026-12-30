package trader.shadow.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import trader.shadow.model.TradingPlan.*;

class ContractTest {
  @Test
  void acceptsOnlyAnUnambiguousFencedObject() throws Exception {
    String json = "{\"verdict\":\"VETO\",\"reason\":\"RISK\"}";
    assertEquals(Verdict.VETO, Agents.parse("```json\n" + json + "\n```", Review.class).verdict());
    assertEquals(Verdict.VETO, Agents.parse("\uFEFF```JSON\r\n" + json + "\r\n```", Review.class).verdict());
    for (String invalid : new String[]{"null", "text " + json, "```\n" + json + " {}\n```"})
      assertThrows(Exception.class, () -> Agents.parse(invalid, Review.class));
  }

  @Test
  void distinguishesSyntaxValidationTimeoutAndInvalidation() {
    assertEquals("JSON_PARSE", Agents.failure(assertThrows(Exception.class,
        () -> Agents.parse("{", Review.class))));
    assertEquals("INVALID_FIELDS", Agents.failure(assertThrows(Exception.class,
        () -> Agents.parse("{\"verdict\":\"APPROVE\",\"reason\":\"RISK\"}", Review.class))));
    assertEquals("TIMEOUT", Agents.failure(new java.util.concurrent.CompletionException(
        new IllegalStateException(new java.net.http.HttpTimeoutException("fixture")))));
    assertEquals("DATA_GAP", Agents.failure(new IllegalStateException("DATA_GAP")));
  }

  @Test
  void ignoresExtraFieldsButRejectsCoercionAndAmbiguity() throws Exception {
    assertEquals(new Review(Verdict.APPROVE, Reason.OK),
        Agents.parse("{\"verdict\":\"APPROVE\",\"reason\":\"OK\",\"sql\":\"select 1\"}", Review.class));
    for (String text :
        new String[] {
          "{\"verdict\":\"APPROVE\",\"reason\":\"OK\"} {}",
          "{\"verdict\":\"VETO\",\"verdict\":\"APPROVE\",\"reason\":\"OK\"}",
          "{\"verdict\":0,\"reason\":\"OK\"}",
          "{\"verdict\":\"UNCERTAIN\",\"reason\":\"OK\"}"
        }) assertThrows(Exception.class, () -> Agents.parse(text, Review.class));
  }

  @Test
  void autonomousPlanUsesTraderLevels() throws Exception {
    var json = """
        {"frame":"M1","action":"OPEN_LONG","low":299,"high":301,"seconds":180,
         "stop":295,"target":310,"cancelAt":296,"reason":"Пробой уровня"}
        """;
    var decision = Agents.parse(json, Decision.class);
    assertTrue(decision.cancelled(java.math.BigDecimal.valueOf(296)));
    assertFalse(decision.cancelled(java.math.BigDecimal.valueOf(296.01)));
    assertEquals("Достигнута цена цели", Agents.parse(json.replace("310", "301.01"), Decision.class)
        .hit(new java.math.BigDecimal("301.01")));
    assertEquals("", Agents.parse(json.replace("295", "280"), Decision.class)
        .hit(java.math.BigDecimal.valueOf(285)));
    for (String invalid : new String[]{json.replace("296", "299"), json.replace("310", "300"),
        json.replace("180", "3601"), json.replace("Пробой уровня", ""), json.replace("OPEN_LONG", "CLOSE")})
      assertThrows(Exception.class, () -> Agents.parse(invalid, Decision.class));
  }

  @Test
  void shortRequiresShortVersion() throws Exception {
    String proposal =
        """
        {"spec":{"id":"BREAKOUT","version":1,"value":5},"action":"OPEN_SHORT","frame":"M1",
         "low":299,"high":301,"seconds":180,"hourMsk":10}
        """;
    var invalid = assertThrows(
        com.fasterxml.jackson.databind.JsonMappingException.class,
        () -> Agents.parse(proposal, Proposal.class));
    assertEquals("ACTION_SPEC", invalid.getCause().getMessage());
    var valid = Agents.parse(proposal.replace("\"version\":1", "\"version\":2"), Proposal.class);
    assertTrue(valid.spec().shorted());
  }

  @Test
  void rejectsShortVersionForLong() {
    assertThrows(
        com.fasterxml.jackson.databind.JsonMappingException.class,
        () ->
            Agents.parse(
                """
        {"spec":{"id":"BREAKOUT","version":2,"value":5},"action":"OPEN_LONG","frame":"M1",
         "low":299,"high":301,"seconds":180,"hourMsk":10}
        """,
                Proposal.class));
  }
}
