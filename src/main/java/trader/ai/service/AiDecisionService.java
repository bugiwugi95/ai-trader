package trader.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.ai.exception.InvalidDecisionException;
import trader.ai.repository.DecisionRepository;
import trader.client.JsonWriter;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.model.TechnicalIndicators;
import trader.market.service.MarketDataService.MarketSnapshot;
import trader.portfolio.model.Portfolio;

@Service
public class AiDecisionService {
  public static final int RESERVE = 1536;
  private final GigaChatQueue queue;
  private final TradingProperties properties;
  private final DecisionRepository decisions;

  private final ObjectMapper mapper;
  private final DecisionParser parser;

  public AiDecisionService(
      GigaChatQueue queue,
      TradingProperties properties,
      DecisionRepository decisions,
      ObjectMapper mapper) {
    this.queue = queue;
    this.properties = properties;
    this.decisions = decisions;
    this.mapper = mapper;
    parser = new DecisionParser(mapper);
  }

  public record Decision(
      Side action, String instrument, String reason, double confidence, boolean review) {}

  public static final class TokenLimitException extends IllegalStateException {
    public TokenLimitException() {
      this("BUDGET");
    }

    TokenLimitException(String reason) {
      super(reason);
    }
  }

  public record Assessment(Side side, String reason) {}

  public Assessment assess(
      String id,
      Mode mode,
      String symbol,
      MarketSnapshot snapshot,
      Portfolio portfolio,
      double maxBuy) {
    var data = snapshot.data();
    if (mode == Mode.MULTI_AGENT) return new Assessment(Side.HOLD, "Режим ещё не активен");
    if (mode == Mode.ALGO) return new Assessment(data.side(), technicalReason(data));
    String prompt = properties.demo() ? "" : prompt(symbol, snapshot, portfolio, maxBuy);
    var models =
        mode == Mode.SINGLE
            ? List.of(properties.single())
            : Arrays.asList(Model.values()).subList(0, properties.calls());
    String uncertainty = "Недостаточная уверенность";
    for (Model m : models) {
      long key;
      Decision d;
      if (properties.demo()) {
        key = decisions.start(id, m.id, mode, Purpose.TRADING, RESERVE, snapshot.id());
        d =
            new Decision(
                demoAction(data),
                symbol,
                "Демо по импульсу MACD",
                0.95,
                mode == Mode.CASCADE && m == Model.LITE);
        decisions.tokens(key, 0);
      } else {
        var task = new GigaChatQueue.Key(id, mode, m, Purpose.TRADING, snapshot.id());
        boolean paperSber = Market.STOCK.symbol().equals(symbol) && !properties.external(Market.STOCK, mode);
        String request = prompt;
        for (int attempt = 1; ; attempt++) {
          var answer = await(queue.submit(task, request, snapshot.expires(properties.demo())));
          key = answer.decisionId();
          try {
            d = parser.parse(answer.content(), symbol, paperSber);
            break;
          } catch (InvalidDecisionException e) {
            decisions.reject(key, e.getMessage());
            decisions.recordFailure(key, e.getMessage(), answer.reply().text());
            if (!paperSber || attempt == 2) throw e;
            request = GigaChatQueue.correction(prompt, e.getMessage());
          }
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
      if (!unclear) return new Assessment(d.action, m.id + ": " + d.reason());
      uncertainty =
          m.id
              + ": "
              + (d.review ? "Нужна перепроверка. " : "Недостаточная уверенность. ")
              + d.reason();
    }
    return new Assessment(Side.HOLD, uncertainty);
  }

  private static Side demoAction(TechnicalIndicators data) {
    if (data.macd() > data.signal()) return Side.BUY;
    if (data.macd() < data.signal()) return Side.SELL;
    return Side.HOLD;
  }

  private static String technicalReason(TechnicalIndicators d) {
    return String.format(
        Locale.ROOT,
        "EMA %.2f / %.2f, MACD %.3f / %.3f, RSI %.1f. %s",
        d.fast(),
        d.slow(),
        d.macd(),
        d.signal(),
        d.rsi(),
        switch (d.side()) {
          case BUY -> "Есть условия для покупки";
          case SELL -> "Есть условия для продажи";
          case HOLD -> "Условия входа и выхода не выполнены";
        });
  }

  private String prompt(String symbol, MarketSnapshot snapshot, Portfolio p, double maxBuy) {
    var d = snapshot.data();
    var prices = snapshot.closes();
    double change = (d.price() / prices.getFirst() - 1) * 100;
    return String.format(
        Locale.ROOT,
        """
        Самостоятельно оцени %s по закрытым свечам 15 мин. Только лонг без добора.
        Учти расходы в обе стороны. При отсутствии преимущества выбери HOLD.
        Закрытия от старых к новым %s, изменение %+.3f%%. RSI %.2f, EMA быстрая/медленная %.4f/%.4f,
        MACD/линия %.4f/%.4f. Деньги %.2f, позиция %s, вход с комиссией %.4f,
        купить можно до %s шт. Комиссия %.3f%% и проскальзывание %.3f%% за сторону.
        Только JSON без Markdown, ровно 5 полей: instrument (тикер), action (BUY/SELL/HOLD),
        reason (краткая конкретная причина по-русски до 500 символов), confidence (число 0..1),
        review (нужна перепроверка, boolean).
        """,
        symbol,
        prices,
        change,
        d.rsi(),
        d.fast(),
        d.slow(),
        d.macd(),
        d.signal(),
        p.cash(),
        p.qty(),
        p.entry(),
        maxBuy,
        properties.fee() * 100,
        properties.slippage() * 100);
  }

  private static GigaChatQueue.Answer await(
      java.util.concurrent.CompletableFuture<GigaChatQueue.Answer> result) {
    try {
      return result.get();
    } catch (InterruptedException e) {
      result.cancel(false);
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Запрос прерван", e);
    } catch (java.util.concurrent.ExecutionException e) {
      if (e.getCause() instanceof RuntimeException cause) throw cause;
      throw new IllegalStateException("Ответ недоступен", e.getCause());
    }
  }
}
