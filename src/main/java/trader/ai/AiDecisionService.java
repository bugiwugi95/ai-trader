package trader.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.ai.repository.DecisionRepository;
import trader.client.JsonWriter;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.TechnicalIndicators;

@Service
public class AiDecisionService {
  private final AiProvider provider;
  private final TradingProperties properties;
  private final DecisionRepository decisions;

  private final ObjectMapper mapper;
  private final ObjectReader reader;

  public AiDecisionService(
      AiProvider provider,
      TradingProperties properties,
      DecisionRepository decisions,
      ObjectMapper mapper) {
    this.provider = provider;
    this.properties = properties;
    this.decisions = decisions;
    this.mapper = mapper;
    reader =
        mapper
            .reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  public record Decision(
      Side action, String instrument, String reason, double confidence, boolean review) {}

  public Decision parse(String text, String symbol) {
    try {
      JsonNode n = reader.readTree(text);
      if (n.size() != 5
          || !symbol.equals(n.required("instrument").textValue())
          || !n.required("confidence").isNumber()
          || !n.required("review").isBoolean()) throw new IllegalArgumentException();
      String reason = n.required("reason").textValue();
      double score = n.get("confidence").asDouble();
      if (reason == null
          || reason.isBlank()
          || reason.length() > 500
          || !(score >= 0 && score <= 1)) throw new IllegalArgumentException();
      return new Decision(
          Side.valueOf(n.required("action").textValue()),
          symbol,
          reason,
          score,
          n.get("review").asBoolean());
    } catch (Exception e) {
      throw new IllegalArgumentException("Некорректное решение", e);
    }
  }

  private static final int RESERVE = 1536;

  public record Assessment(Side side, String reason) {}

  public synchronized Assessment assess(
      String id, Mode mode, String symbol, TechnicalIndicators data) {
    if (mode == Mode.ALGO || data.side() == Side.HOLD)
      return new Assessment(
          data.side(), mode == Mode.ALGO ? "Технический сигнал" : "Нет сигнала для подтверждения");
    var models =
        mode == Mode.SINGLE
            ? List.of(properties.single())
            : Arrays.asList(Model.values()).subList(0, properties.calls());
    for (Model m : models) {
      int used = decisions.used(RESERVE);
      if (!properties.demo() && used + RESERVE > properties.dailyTokens())
        throw new IllegalStateException("Лимит токенов");
      long key = decisions.start(id, m.id);
      Decision d;
      if (properties.demo()) {
        d =
            new Decision(
                data.side(), symbol, "Демонстрация", 0.95, mode == Mode.CASCADE && m == Model.LITE);
        decisions.tokens(key, 0);
      } else {
        d = requestDecision(key, m, symbol, data);
      }
      boolean unclear = d.review || d.confidence < properties.confidence();
      String verdict =
          switch (d.action) {
            case BUY -> "Покупка";
            case SELL -> "Продажа";
            case HOLD -> "Ждать";
          };
      decisions.complete(
          key, verdict + (unclear ? " (неоднозначно)" : ""), JsonWriter.write(mapper, d));
      if (!unclear) {
        boolean confirmed = d.action == data.side();
        return new Assessment(
            confirmed ? d.action : Side.HOLD,
            m.id
                + " "
                + d.action
                + ": "
                + d.reason()
                + (confirmed ? "" : " (сигнал не подтверждён)"));
      }
    }
    return new Assessment(Side.HOLD, "Нет уверенного подтверждения ИИ");
  }

  private Decision requestDecision(long key, Model m, String symbol, TechnicalIndicators data) {
    String prompt =
        "Проверь сигнал для длинной позиции. Ответ только JSON с полями action (BUY, SELL или"
            + " HOLD), instrument (точный тикер), reason (кратко по-русски), confidence (число"
            + " 0..1), review (нужен дополнительный анализ, boolean). "
            + symbol
            + " "
            + JsonWriter.write(mapper, data);
    var response = provider.ask(m, prompt);
    decisions.tokens(key, response.tokens());
    if (response.tokens() > RESERVE || !response.complete())
      throw new IllegalStateException("Незавершённый ответ модели");
    return parse(response.text(), symbol);
  }
}
