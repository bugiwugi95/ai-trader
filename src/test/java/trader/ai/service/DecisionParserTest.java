package trader.ai.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import trader.ai.client.GigaChatClient;
import trader.ai.exception.InvalidDecisionException;
import trader.config.TradingProperties.Side;

class DecisionParserTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final DecisionParser parser = new DecisionParser(mapper);
  private static final String JSON =
"""
{"action":"SELL","instrument":"SBER","reason":"Сигнал MACD","confidence":0.7,"review":false}
"""
          .strip();

  @Test
  void decodesFencedChatCompletion() throws Exception {
    String content = "```json\n" + JSON + "\n```";
    var response =
        mapper.valueToTree(
            Map.of(
                "choices",
                List.of(
                    Map.of(
                        "finish_reason",
                        "stop",
                        "message",
                        Map.of("role", "assistant", "content", content))),
                "usage",
                Map.of("total_tokens", 264)));
    var reply = GigaChatClient.decode(response);
    assertEquals(264, reply.tokens());
    assertTrue(reply.complete());
    assertThrows(
        com.fasterxml.jackson.core.JsonProcessingException.class,
        () -> mapper.readTree(reply.text()));
    var decision = parser.parse(reply.text(), "SBER");
    assertEquals(Side.SELL, decision.action());
    assertEquals(0.7, decision.confidence());
    assertFalse(decision.review());
  }

  @Test
  void plainAndFencedAreEquivalent() {
    var expected = parser.parse(JSON, "SBER");
    for (String tag : List.of("json", "JSON", ""))
      assertEquals(expected, parser.parse("  ```" + tag + "\r\n" + JSON + "\r\n```  ", "SBER"));
  }

  @Test
  void rejectsAmbiguousInputAndMalformedDecisions() {
    String block = "```json\n" + JSON + "\n```";
    assertEquals(parser.parse(JSON, "SBER"),
        parser.parse(JSON.replace("{", "{\"extra\":true,"), "SBER"));
    for (String invalid :
        Arrays.asList(
            null,
            "",
            "{}",
            "[]",
            "null",
            JSON + JSON,
            block + block,
            "text " + block,
            block + " text",
            block.replace("json", "yaml"),
            block.substring(0, block.length() - 1),
            JSON.replace("0.7", "1.2"),
            JSON.replace("0.7", "\"0.7\""),
            JSON.replace("SELL", "SHORT"),
            JSON.replace("SBER", "BTC"),
            JSON.replace("false", "0"),
            JSON.replace("Сигнал MACD", " "),
            JSON.replace("{", "{\"review\":true,")))
      assertThrows(InvalidDecisionException.class, () -> parser.parse(invalid, "SBER"));
  }

  @Test
  void missingUsagePreservesReservation() {
    assertThrows(
        InvalidDecisionException.class, () -> GigaChatClient.decode(mapper.createObjectNode()));
  }
}
