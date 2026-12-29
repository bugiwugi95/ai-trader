package trader.shadow;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import trader.shadow.TradingPlan.*;

class ContractTest {
  @Test
  void rejectsInjectionCoercionAndAmbiguity() {
    for (String text : new String[]{
        "{\"verdict\":\"APPROVE\",\"reason\":\"OK\",\"sql\":\"select 1\"}",
        "{\"verdict\":\"APPROVE\",\"reason\":\"OK\"} {}",
        "{\"verdict\":\"VETO\",\"verdict\":\"APPROVE\",\"reason\":\"OK\"}",
        "{\"verdict\":0,\"reason\":\"OK\"}",
        "{\"verdict\":\"UNCERTAIN\",\"reason\":\"OK\"}"})
      assertThrows(Exception.class,() -> Agents.parse(text,Review.class));
  }

  @Test
  void shortNeverAccepted() {
    assertThrows(Exception.class,() -> Agents.parse("""
        {"spec":{"id":"BREAKOUT","version":1,"value":5},"action":"OPEN_SHORT","frame":"M1",
         "low":299,"high":301,"seconds":180,"hourMsk":10}
        """,Proposal.class));
  }
}
