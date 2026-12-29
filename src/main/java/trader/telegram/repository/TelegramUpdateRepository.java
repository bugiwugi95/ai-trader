package trader.telegram.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class TelegramUpdateRepository {
  private final JdbcTemplate db;

  public TelegramUpdateRepository(JdbcTemplate db) {
    this.db = db;
  }

  public long offset() {
    return db.queryForObject("select next_update from settings", Long.class);
  }

  @Transactional
  public boolean accept(long next, Boolean running, Boolean notifications) {
    if (db.update(
            "update settings set next_update=? where next_update<? and owner_id=?",
            next,
            next,
            trader.AiTraderApplication.INSTANCE)
        == 0) return false;
    if (running != null)
      db.update("update settings set running=?, generation=generation+?", running, running ? 0 : 1);
    if (notifications != null)
      db.update("update settings set cycle_notifications=?", notifications);
    return true;
  }
}
