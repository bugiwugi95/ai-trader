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
  void rejectsInjectionCoercionAndAmbiguity() {
    for (String text :
        new String[] {
          "{\"verdict\":\"APPROVE\",\"reason\":\"OK\",\"sql\":\"select 1\"}",
          "{\"verdict\":\"APPROVE\",\"reason\":\"OK\"} {}",
          "{\"verdict\":\"VETO\",\"verdict\":\"APPROVE\",\"reason\":\"OK\"}",
          "{\"verdict\":0,\"reason\":\"OK\"}",
          "{\"verdict\":\"UNCERTAIN\",\"reason\":\"OK\"}"
        }) assertThrows(Exception.class, () -> Agents.parse(text, Review.class));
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
