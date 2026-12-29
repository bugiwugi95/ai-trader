package trader.shadow.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import trader.shadow.model.TradingPlan.*;

class ContractTest {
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
    assertThrows(
        com.fasterxml.jackson.databind.JsonMappingException.class,
        () -> Agents.parse(proposal, Proposal.class));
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
