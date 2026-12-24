package trader.ai.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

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
