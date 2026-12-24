package trader.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.ai.repository.DecisionRepository;
import trader.client.JsonWriter;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.TechnicalIndicators;

@Service
public class AiDecisionService {
  public static final int RESERVE = 1536;
  private final AiProvider provider;
  private final TradingProperties properties;
  private final DecisionRepository decisions;

  private final ObjectMapper mapper;
  private final DecisionParser parser;

  public AiDecisionService(
      AiProvider provider,
      TradingProperties properties,
      DecisionRepository decisions,
      ObjectMapper mapper) {
    this.provider = provider;
    this.properties = properties;
    this.decisions = decisions;
    this.mapper = mapper;
    parser = new DecisionParser(mapper);
  }

  public record Decision(
      Side action, String instrument, String reason, double confidence, boolean review) {}

  public static final class TokenLimitException extends IllegalStateException {}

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
      if (!properties.demo() && (long) used + RESERVE > properties.dailyTokens())
        throw new TokenLimitException();
      long key = decisions.start(id, m.id);
      Decision d;
      if (properties.demo()) {
        d =
            new Decision(
                data.side(), symbol, "Демонстрация", 0.95, mode == Mode.CASCADE && m == Model.LITE);
        decisions.tokens(key, 0);
      } else {
        try {
          d = requestDecision(key, m, symbol, data);
        } catch (InvalidDecisionException e) {
          decisions.reject(key, e.getMessage());
          throw e;
        }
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
        "Проверь сигнал для длинной позиции. Верни ровно один JSON-объект без Markdown и пояснений."
            + " Ровно пять полей: action (BUY, SELL или HOLD), instrument (точный тикер), reason"
            + " (непустая строка до 500 символов по-русски), confidence (число 0..1), review (нужен"
            + " дополнительный анализ, boolean). "
            + symbol
            + " "
            + JsonWriter.write(mapper, data);
    var response = provider.ask(m, prompt);
    decisions.tokens(key, response.tokens());
    if (response.tokens() > RESERVE)
      throw new InvalidDecisionException("Ответ превысил резерв токенов");
    if (!response.complete()) throw new InvalidDecisionException("Генерация не завершена");
    return parser.parse(response.text(), symbol);
  }
}
