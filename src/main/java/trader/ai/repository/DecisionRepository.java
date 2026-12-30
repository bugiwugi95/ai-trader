package trader.ai.repository;

import java.util.*;
import trader.ai.model.TokenBudget;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.config.TradingProperties.*;

@Repository
public class DecisionRepository {
  private final JdbcTemplate db;

  public DecisionRepository(JdbcTemplate db) {
    this.db = db;
  }

  private static final String TODAY =
      """
       from decisions where (coalesce(accounted_at,at_time)>=date_trunc('day',statement_timestamp(),'Europe/Moscow')
         or tokens is null and at_time>=date_trunc('day',statement_timestamp(),'Europe/Moscow')-interval '5 minutes')
      """;

  public record BudgetUsage(String model, Purpose purpose, long confirmed, long unknown) {
    public long charged() {
      return confirmed + unknown;
    }
  }

  public java.util.List<BudgetUsage> budgets() {
    return db.query(
        """
        select model,purpose,coalesce(sum(tokens),0),
               coalesce(sum(reserved) filter (where tokens is null),0)
        """
            + TODAY
            + " group by model,purpose",
        (rs, row) ->
            new BudgetUsage(
                rs.getString(1), Purpose.valueOf(rs.getString(2)), rs.getLong(3), rs.getLong(4)));
  }

  public Map<TokenBudget, Long> limits() {
    var values = new EnumMap<TokenBudget, Long>(TokenBudget.class);
    db.query("select budget,tokens from ai_limits where budget in ('LITE','MAX','ULTRA','PRO')", rs -> {
      values.put(TokenBudget.valueOf(rs.getString(1)), rs.getLong(2));
    });
    return values;
  }

  public boolean shadowBlocked(UUID snapshot) {
    return db.queryForObject("""
        select not exists(select from settings s join agent_memory a using(generation)
          where s.id=1 and s.owner_id=? and s.running and s.shadow_enabled and not s.halted
          and a.snapshot=? and a.trust='PENDING')
        """, Boolean.class, trader.AiTraderApplication.INSTANCE, snapshot);
  }

  public long used() {
    return db.queryForObject(
        "select coalesce(sum(coalesce(tokens,reserved)),0)" + TODAY, Long.class);
  }

  public long used(String model, Purpose purpose) {
    return db.queryForObject(
        "select coalesce(sum(coalesce(tokens,reserved)),0)" + TODAY + " and model=? and purpose=?",
        Long.class,
        model,
        purpose.name());
  }

  @Transactional
  public OptionalLong reserve(
      String id,
      String model,
      Mode mode,
      Purpose purpose,
      long limit,
      int reserve,
      UUID snapshot) {
    if (!db.queryForObject(
        "select owner_id=? from settings where id=1 for update",
        Boolean.class,
        trader.AiTraderApplication.INSTANCE)) return OptionalLong.empty();
    if (mode == Mode.MULTI_AGENT
        && id != null
        && !db.queryForObject(
            """
        select exists(select from agent_memory a join settings s using(generation)
          where s.running and s.shadow_enabled and not s.halted and a.snapshot=? and a.model=? and a.trust='PENDING')
        """,
            Boolean.class,
            snapshot,
            model)) return OptionalLong.empty();
    // Telegram updates lock the same settings row. Re-read all overrides after waiting.
    var overrides = limits();
    limit = TokenBudget.role(model).map(overrides::get).orElse(limit);
    if (reserve < 1 || limit < reserve) return OptionalLong.empty();
    long charged = db.queryForObject(
        "select coalesce(sum(coalesce(tokens,reserved)),0)" + TODAY + " and model=?",
        Long.class, model);
    if (charged > limit - reserve) return OptionalLong.empty();
    long key = start(id, model, mode, purpose, reserve, snapshot);
    if (mode == Mode.MULTI_AGENT && id != null)
      db.update(
          "update decisions set agent_role=(select role from agent_memory where snapshot=? and model=?) where id=?",
          snapshot,
          model,
          key);
    return OptionalLong.of(key);
  }

  public long start(
      String id, String model, Mode mode, Purpose purpose, int reserve, java.util.UUID snapshot) {
    return db.queryForObject(
        """
        insert into decisions(portfolio,model,mode_id,purpose,reserved,snapshot_id,verdict,at_time)
        values(?,?,?,?,?,?,'Ошибка или нет ответа',clock_timestamp()) returning id
        """,
        Long.class,
        id,
        model,
        mode == null ? null : mode.name(),
        purpose.name(),
        reserve,
        snapshot);
  }

  @Transactional
  public void tokens(long key, int count) {
    db.queryForObject("select id from settings where id=1 for update", Integer.class);
    if (count < 0
        || db.update(
                "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
                count,
                key)
            != 1) throw new IllegalStateException("Неверное списание токенов");
  }

  public void recordFailure(long key, String code, String response) {
    db.update("""
        insert into model_failures(decision_id,snapshot,model,role,error_code,response_excerpt)
        select id,snapshot_id,model,agent_role,?,? from decisions where id=?
        on conflict (decision_id) do nothing
        """, code, diagnostic(response), key);
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3600000)
  public void purgeFailures() {
    db.update("delete from model_failures where created_at < now() - interval '7 days'");
  }

  // Never persist free text, unknown keys, headers or parser messages from untrusted replies.
  private static final Set<String> FIELDS = Set.of("action", "frame", "low", "high", "seconds",
      "stop", "target", "cancelAt", "reason", "instrument", "confidence", "review", "regime",
      "opportunity", "change", "reconsider", "pattern", "spec", "id", "version", "value", "alternative");
  private static final Set<String> NUMBERS = Set.of("low", "high", "seconds", "stop", "target",
      "cancelAt", "confidence", "version", "value", "alternative");
  private static final Set<String> VALUES = Set.of("SBER", "BUY", "SELL", "OPEN_LONG", "OPEN_SHORT",
      "CLOSE", "HOLD", "M1", "M5", "M15", "H1");
  private static final com.fasterxml.jackson.core.JsonFactory JSON = new com.fasterxml.jackson.core.JsonFactory();

  private static String diagnostic(String response) {
    if (response == null) return null;
    String text = response.strip().replaceFirst("^\uFEFF?```(?i:json)?", "").strip();
    var out = new StringBuilder("chars=" + response.length());
    try (var parser = JSON.createParser(text.substring(0, Math.min(4096, text.length())))) {
      while (out.length() < 1000 && parser.nextToken() != null) {
        String name = parser.currentName();
        boolean known = name != null && FIELDS.contains(name);
        if (!known && parser.currentToken().isStructStart() && name != null) {
          parser.skipChildren();
          out.append(" [hidden]");
          continue;
        }
        out.append(' ').append(switch (parser.currentToken()) {
          case FIELD_NAME -> known ? name + "=" : "?=";
          case VALUE_STRING -> known && VALUES.contains(parser.getText()) ? parser.getText() : "[text]";
          case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT ->
              known && NUMBERS.contains(name) && parser.getTextLength() <= 16 ? parser.getText() : "[number]";
          default -> parser.getText();
        });
      }
    } catch (java.io.IOException malformed) {
      out.append(" [invalid JSON]");
    }
    return out.toString();
  }

  public void reject(long key, String reason) {
    db.update("update decisions set verdict=? where id=?", "Отклонено: " + reason, key);
  }

  public void complete(long key, String verdict, String json) {
    db.update("update decisions set verdict=?,details=?::jsonb where id=?", verdict, json, key);
  }
}
