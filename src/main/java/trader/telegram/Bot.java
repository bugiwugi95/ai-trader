package trader.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import trader.config.Options;
import trader.portfolio.*;

@Component
public class Bot {
  private final Notify api;
  private final Ledger ledger;
  private final JdbcTemplate db;
  private final Options c;
  private final TransactionTemplate tx;

  public Bot(Notify api, Ledger ledger, JdbcTemplate db, Options c, TransactionTemplate tx) {
    this.api = api;
    this.ledger = ledger;
    this.db = db;
    this.c = c;
    this.tx = tx;
  }

  static final String[] commands = {
    "start",
    "status",
    "portfolio",
    "trades",
    "analysis",
    "models",
    "tokens",
    "report",
    "settings",
    "run",
    "stop"
  };
  static final String[] labels = {
    "Меню",
    "Состояние",
    "Портфели",
    "Сделки",
    "Анализ",
    "Модели",
    "Токены",
    "Доходность",
    "Настройки",
    "Запустить",
    "Остановить"
  };

  private Object keyboard() {
    var rows = new ArrayList<List<Map<String, String>>>();
    for (int i = 0; i < commands.length; i++) {
      if (i % 2 == 0) rows.add(new ArrayList<>());
      rows.getLast().add(Map.of("text", labels[i], "callback_data", "/" + commands[i]));
    }
    return Map.of("inline_keyboard", rows);
  }

  @Scheduled(fixedDelay = 1000)
  public void poll() {
    if (!api.enabled()) return;
    try {
      long offset = db.queryForObject("select next_update from settings", Long.class);
      for (var update :
          api.call(
              "getUpdates",
              Map.of(
                  "timeout",
                  20,
                  "offset",
                  offset,
                  "allowed_updates",
                  List.of("message", "callback_query")))) handle(update);
    } catch (Exception e) {
      System.err.println("Ошибка опроса Telegram");
    }
  }

  static boolean allowed(long owner, JsonNode sender, JsonNode message) {
    return owner > 0
        && sender.path("from").path("id").asLong() == owner
        && message.path("chat").path("id").asLong() == owner
        && "private".equals(message.path("chat").path("type").asText());
  }

  void handle(JsonNode update) {
    long next = update.required("update_id").asLong() + 1;
    boolean button = update.has("callback_query");
    var event = button ? update.get("callback_query") : update;
    var message = event.path("message");
    boolean allowed = allowed(api.owner, button ? event : message, message);
    String command = (button ? event.path("data") : message.path("text")).asText();
    Boolean fresh =
        tx.execute(
            status -> {
              if (db.update("update settings set next_update=? where next_update<?", next, next)
                  == 0) return false;
              if (allowed && (command.equals("/run") || command.equals("/stop")))
                db.update("update settings set running=?", command.equals("/run"));
              return true;
            });
    if (!allowed || !Boolean.TRUE.equals(fresh)) return;
    if (button)
      try {
        api.call("answerCallbackQuery", Map.of("callback_query_id", event.required("id").asText()));
      } catch (Exception ignored) {
        /* Истёк срок ответа на кнопку. */
      }
    api.call(
        "sendMessage",
        Map.of("chat_id", api.owner, "text", answer(command), "reply_markup", keyboard()));
  }

  private String rows(String query) {
    var list = db.queryForList(query, String.class);
    return list.isEmpty() ? "Пока нет данных" : String.join("\n", list);
  }

  String answer(String command) {
    String prefix =
        c.demo() ? "ДЕМО · синтетические данные\n" : "Эксперимент · без реальных заявок\n";
    return prefix
        + switch (command) {
          case "/stop", "/run", "/status" ->
              (ledger.running()
                      ? "Запущен, анализ по расписанию"
                      : "Остановлен, позиции не закрываются")
                  + "\nЗаявок на сверке: "
                  + db.queryForObject(
                      "select count(*) from orders where status='PENDING'", Integer.class);
          case "/portfolio", "/report" -> summary(command.equals("/report"));
          case "/trades" ->
              rows(
                  "select to_char(t.at_time at time zone 'Europe/Moscow','DD.MM HH24:MI')||'"
                      + " '||portfolio||case side when 'BUY' then ' куплено ' else ' продано '"
                      + " end||t.quantity||' по '||round(price,2)||' сбор '||round(commission,4)"
                      + " from trades t join orders o on t.order_id=o.id order by t.at_time desc"
                      + " limit 12");
          case "/analysis" ->
              rows(
                  "select portfolio||' · '||model||' — '||verdict||coalesce(', уверенность"
                      + " '||round((details->>'confidence')::numeric*100)||'%','') from decisions"
                      + " order by id desc limit 12");
          case "/models" ->
              rows(
                  "select model||' — попыток '||count(*)||', ответов '||count(details)||', доп."
                      + " анализ '||count(*) filter(where verdict like '%неоднозначно%') from"
                      + " decisions group by model");
          case "/tokens" ->
              rows(
                      "select model||' — сегодня '||coalesce(sum(tokens) filter(where"
                          + " at_time>=date_trunc('day',now(),'Europe/Moscow')),0)||', всего"
                          + " '||coalesce(sum(tokens),0)||', без данных сегодня '||count(*)"
                          + " filter(where tokens is null and"
                          + " at_time>=date_trunc('day',now(),'Europe/Moscow')) from decisions"
                          + " group by model")
                  + "\nЛимит в день "
                  + c.dailyTokens()
                  + ". Резерв без данных — 1536 за вызов.";
          case "/settings" ->
              ("Интервал %d мин, RSI %d, EMA %d/%d, MACD %d\n"
                   + "Позиция %.1f%%, дневной убыток %.1f%%, просадка %.1f%%, стоп %.1f%%, цель"
                   + " %.1f%%\n"
                   + "Модель %s, каскад до %d вызовов. Изменения через конфигурацию.")
                  .formatted(
                      c.minutes(),
                      c.rsi(),
                      c.fast(),
                      c.slow(),
                      c.signal(),
                      100 * c.position(),
                      100 * c.dailyLoss(),
                      100 * c.drawdown(),
                      100 * c.stopLoss(),
                      100 * c.takeProfit(),
                      c.single().id,
                      c.calls());
          default -> "AI Trader · главное меню\nВыберите действие";
        };
  }

  String summary(boolean report) {
    var out = new StringBuilder();
    for (var m : c.markets())
      for (var mode : c.modes()) {
        String id = c.id(m, mode);
        Book b = ledger.load(id);
        out.append(id).append(" · %.2f %s".formatted(b.equity(), m.currency()));
        out.append(
                report
                    ? " · с начала %+.2f%%, за день %+.2f%%, от пика %+.2f%%"
                        .formatted(
                            100 * (b.equity() / b.initial - 1),
                            100 * (b.equity() / b.opening - 1),
                            100 * (b.equity() / b.peak - 1))
                    : " · доступно %.2f, позиция %.8f, вход %.2f, цена %.2f"
                        .formatted(b.cash, b.qty, b.entry, b.mark))
            .append("\n");
      }
    return out.toString();
  }

  @Scheduled(cron = "0 55 23 * * *", zone = "Europe/Moscow")
  public void daily() {
    api.send(answer("/report"));
  }
}
