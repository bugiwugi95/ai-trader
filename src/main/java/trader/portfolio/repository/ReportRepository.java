package trader.portfolio.repository;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import trader.config.TradingProperties;

@Repository
public class ReportRepository {
  private final JdbcTemplate db;

  private final TradingProperties properties;

  public ReportRepository(JdbcTemplate db, TradingProperties properties) {
    this.properties = properties;
    this.db = db;
  }

  private SqlArrayValue experiments() {
    return new SqlArrayValue("text", properties.experiments().toArray());
  }

  public List<String> trades() {
    return db.queryForList(
        "select to_char(t.at_time at time zone 'Europe/Moscow','DD.MM HH24:MI')||'"
            + " '||portfolio||case side when 'BUY' then ' куплено ' else ' продано '"
            + " end||t.quantity||' по '||round(price,2)||' сбор '||round(commission,4) from trades"
            + " t join orders o on t.order_id=o.id where split_part(portfolio,' ',1)=any(?) order"
            + " by t.at_time desc limit 12",
        String.class,
        experiments());
  }

  public List<String> models() {
    return db.queryForList(
        "select model||' — попыток '||count(*)||', ответов '||count(details)||', доп."
            + " анализ '||count(*) filter(where verdict like '%неоднозначно%') from"
            + " decisions where split_part(portfolio,' ',1)=any(?) group by model",
        String.class, experiments());
  }

  public List<String> tokens() {
    return db.queryForList(
        "select model||' — сегодня '||coalesce(sum(tokens) filter(where"
            + " at_time>=date_trunc('day',now(),'Europe/Moscow')),0)||', всего"
            + " '||coalesce(sum(tokens),0)||', без данных сегодня '||count(*)"
            + " filter(where tokens is null and"
            + " at_time>=date_trunc('day',now(),'Europe/Moscow')) from decisions"
            + " where split_part(portfolio,' ',1)=any(?) group by model",
        String.class,
        experiments());
  }

  public int pending() {
    return db.queryForObject(
        "select count(*) from orders where status='PENDING' and split_part(portfolio,' ',1)=any(?)",
        Integer.class,
        experiments());
  }
}
