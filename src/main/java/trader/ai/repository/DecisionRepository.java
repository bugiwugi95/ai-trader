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
    db.query("select budget,tokens from ai_limits", rs -> {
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
      long total,
      long limit,
      int reserve,
      java.util.UUID snapshot) {
    return reserve(id, model, mode, purpose, total, limit, Long.MAX_VALUE, reserve, snapshot);
  }

  @Transactional
  public OptionalLong reserve(String id, String model, Mode mode, Purpose purpose,
      long total, long limit, long purposeLimit, int reserve, UUID snapshot) {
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
    total = overrides.getOrDefault(TokenBudget.TOTAL, total);
    limit = TokenBudget.role(model, purpose).map(overrides::get).orElse(limit);
    long group = overrides.getOrDefault(TokenBudget.group(purpose), purposeLimit);
    if (group != Long.MAX_VALUE && db.queryForObject(
        "select coalesce(sum(coalesce(tokens,reserved)),0)" + TODAY + " and purpose=?",
        Long.class, purpose.name()) > group - reserve) return OptionalLong.empty();
    if (reserve < 1
        || total < reserve
        || limit < reserve
        || used() > total - reserve
        || used(model, purpose) > limit - reserve) return OptionalLong.empty();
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

  public void reject(long key, String reason) {
    db.update("update decisions set verdict=? where id=?", "Отклонено: " + reason, key);
  }

  public void complete(long key, String verdict, String json) {
    db.update("update decisions set verdict=?,details=?::jsonb where id=?", verdict, json, key);
  }
}
