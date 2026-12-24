package trader.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import trader.config.*;
import trader.config.Options.*;
import trader.market.Indicators;

@Component
public class Advisor {
  private final Giga giga;
  private final Options c;
  private final JdbcTemplate db;
  private final Web web;
  private final ObjectReader reader;

  public Advisor(Giga giga, Options c, JdbcTemplate db, Web web, ObjectMapper mapper) {
    this.giga = giga;
    this.c = c;
    this.db = db;
    this.web = web;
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
      throw new IllegalArgumentException("Некорректное решение");
    }
  }

  private static final int RESERVE = 1536;

  public synchronized Side confirm(String id, Mode mode, String symbol, Indicators data) {
    if (mode == Mode.ALGO || data.side() == Side.HOLD) return data.side();
    var models =
        mode == Mode.SINGLE
            ? List.of(c.single())
            : Arrays.asList(Model.values()).subList(0, c.calls());
    for (Model m : models) {
      int used =
          db.queryForObject(
              "select coalesce(sum(coalesce(tokens,?)),0) from decisions where"
                  + " at_time>=date_trunc('day',now(),'Europe/Moscow')",
              Integer.class,
              RESERVE);
      if (!c.demo() && used + RESERVE > c.dailyTokens())
        throw new IllegalStateException("Лимит токенов");
      long key =
          db.queryForObject(
              "insert into decisions(portfolio,model,verdict) values(?,?,'Ошибка или нет ответа')"
                  + " returning id",
              Long.class,
              id,
              m.id);
      Decision d;
      if (c.demo()) {
        d =
            new Decision(
                data.side(), symbol, "Демонстрация", 0.95, mode == Mode.CASCADE && m == Model.LITE);
        db.update("update decisions set tokens=0 where id=?", key);
      } else {
        String prompt =
            "Проверь сигнал для длинной позиции. Ответ только JSON с полями action (BUY, SELL или"
                + " HOLD), instrument (точный тикер), reason (кратко по-русски), confidence (число"
                + " 0..1), review (нужен дополнительный анализ, boolean). "
                + symbol
                + " "
                + web.json(data);
        var response = giga.ask(m, prompt);
        var tokens = response.required("usage").required("total_tokens");
        if (!tokens.isIntegralNumber() || !tokens.canConvertToInt() || tokens.asInt() < 1)
          throw new IllegalArgumentException();
        db.update("update decisions set tokens=? where id=?", tokens.asInt(), key);
        var choice = response.required("choices").required(0);
        if (tokens.asInt() > RESERVE || !"stop".equals(choice.required("finish_reason").asText()))
          throw new IllegalStateException();
        d = parse(choice.required("message").required("content").textValue(), symbol);
      }
      boolean unclear = d.review || d.confidence < c.confidence();
      String verdict =
          switch (d.action) {
            case BUY -> "Покупка";
            case SELL -> "Продажа";
            case HOLD -> "Ждать";
          };
      db.update(
          "update decisions set verdict=?,details=?::jsonb where id=?",
          verdict + (unclear ? " (неоднозначно)" : ""),
          web.json(d),
          key);
      if (!unclear) return d.action == data.side() ? d.action : Side.HOLD;
    }
    return Side.HOLD;
  }
}
