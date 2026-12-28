package trader.ai.repository;

import java.util.OptionalLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.config.TradingProperties.Mode;

@Repository
public class DecisionRepository {
  private final JdbcTemplate db;

  public DecisionRepository(JdbcTemplate db) {
    this.db = db;
  }

  public int used(int reserve) {
    return db.queryForObject(
        "select coalesce(sum(coalesce(tokens,?)),0) from decisions where"
            + " at_time>=date_trunc('day',now(),'Europe/Moscow')",
        Integer.class,
        reserve);
  }

  public int usedByStrategy(int reserve, Mode mode) {
    // Existing portfolio IDs end in the model name for SINGLE and Каскад for CASCADE.
    return db.queryForObject(
        """
        select coalesce(sum(coalesce(tokens,?)),0) from decisions
        where at_time>=date_trunc('day',now(),'Europe/Moscow')
          and (portfolio like '% Каскад')=?
        """,
        Integer.class, reserve, mode == Mode.CASCADE);
  }

  @Transactional
  public OptionalLong reserve(String id, String model, Mode mode, int limit, int reserve) {
    // Serialize the budget check and insert across JVMs. Release before calling the provider.
    db.queryForObject("select id from settings where id=1 for update", Integer.class);
    if ((long) used(reserve) + reserve > limit
        || (long) usedByStrategy(reserve, mode) + reserve > limit / 2)
      return OptionalLong.empty();
    return OptionalLong.of(start(id, model));
  }

  public long start(String id, String model) {
    return db.queryForObject(
        "insert into decisions(portfolio,model,verdict) values(?,?,'Ошибка или нет ответа')"
            + " returning id",
        Long.class,
        id,
        model);
  }

  public void tokens(long key, int count) {
    db.update("update decisions set tokens=? where id=?", count, key);
  }

  public void reject(long key, String reason) {
    db.update("update decisions set verdict=? where id=?", "Отклонено: " + reason, key);
  }

  public void complete(long key, String verdict, String json) {
    db.update("update decisions set verdict=?,details=?::jsonb where id=?", verdict, json, key);
  }
}
