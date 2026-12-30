package trader.ai.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.util.Set;
import trader.ai.exception.InvalidDecisionException;
import trader.config.TradingProperties.Side;

final class DecisionParser {
  private static final Set<String> FIELDS =
      Set.of("action", "instrument", "reason", "confidence", "review");
  private final ObjectReader reader;

  DecisionParser(ObjectMapper mapper) {
    reader =
        mapper
            .reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  private static String unwrap(String content) {
    if (content == null || content.isBlank())
      throw new InvalidDecisionException("Пустое поле message.content");
    String text = content.strip();
    if (!text.startsWith("```")) return text;
    int start = text.indexOf('\n'), end = text.lastIndexOf('\n');
    if (start < 0 || end <= start || !text.substring(end + 1).strip().equals("```"))
      throw new InvalidDecisionException("Некорректный Markdown-блок");
    String language = text.substring(3, start).strip();
    if (!language.isEmpty() && !language.equalsIgnoreCase("json"))
      throw new InvalidDecisionException("Ожидался Markdown-блок JSON");
    return text.substring(start + 1, end).strip();
  }

  AiDecisionService.Decision parse(String content, String symbol) {
    return parse(content, symbol, true);
  }

  AiDecisionService.Decision parse(String content, String symbol, boolean ignoreExtra) {
    JsonNode node;
    try {
      node = reader.readTree(unwrap(content));
    } catch (JsonProcessingException e) {
      throw new InvalidDecisionException(
          "Ожидался один корректный JSON-объект без повторяющихся полей");
    }
    if (node == null
        || !node.isObject()
        || !FIELDS.stream().allMatch(node::has))
      throw new InvalidDecisionException("Отсутствуют обязательные поля решения");
    if (!ignoreExtra && node.size() != FIELDS.size())
      throw new InvalidDecisionException("Нужны ровно пять полей решения");
    if (!symbol.equals(node.get("instrument").textValue()))
      throw new InvalidDecisionException("Тикер не совпадает с запросом");
    String action = node.get("action").textValue();
    if (action == null) throw new InvalidDecisionException("action должен быть строкой");
    Side side;
    try {
      side = Side.valueOf(action);
    } catch (IllegalArgumentException e) {
      throw new InvalidDecisionException("Недопустимый action, ожидается BUY, SELL или HOLD");
    }
    String reason = node.get("reason").textValue();
    if (reason == null || reason.isBlank() || reason.length() > 500)
      throw new InvalidDecisionException("reason должен содержать от 1 до 500 символов");
    var confidence = node.get("confidence");
    double score = confidence.doubleValue();
    if (!confidence.isNumber() || !(score >= 0 && score <= 1))
      throw new InvalidDecisionException("confidence должен быть числом от 0 до 1");
    if (!node.get("review").isBoolean())
      throw new InvalidDecisionException("review должен быть логическим значением");
    return new AiDecisionService.Decision(
        side, symbol, reason, score, node.get("review").booleanValue());
  }
}
