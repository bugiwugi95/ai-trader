package trader.portfolio.repository;

import java.math.BigDecimal;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Side;

@Repository
public class ReportRepository {
  private final JdbcTemplate db;
  private final TradingProperties properties;

  public ReportRepository(JdbcTemplate db, TradingProperties properties) {
    this.db = db;
    this.properties = properties;
  }

  private SqlArrayValue experiments() {
    return new SqlArrayValue("text", properties.experiments().toArray());
  }

  private static final String SCOPE =
      " split_part(portfolio,' ',1)=any(?) and split_part(portfolio,' ',2)='SBER' ";

  public record Trade(
      Instant time,
      String portfolio,
      Side side,
      BigDecimal quantity,
      BigDecimal price,
      BigDecimal fee,
      boolean shortLeg,
      BigDecimal realized) {}

  public List<Trade> trades(String id) {
    return db.query(
        "select t.at_time,o.portfolio,o.side,t.quantity,t.price,t.commission,o.short_leg,o.realized from trades t join"
            + " orders o on t.order_id=o.id where "
            + SCOPE + " and o.portfolio=? order by t.at_time desc limit 5",
        (rs, n) ->
            new Trade(
                rs.getTimestamp(1).toInstant(),
                rs.getString(2),
                Side.valueOf(rs.getString(3)),
                rs.getBigDecimal(4),
                rs.getBigDecimal(5),
                rs.getBigDecimal(6), rs.getBoolean(7), rs.getBigDecimal(8)),
        experiments(), id);
  }

  public BigDecimal entryPrice(String id, Side opening) {
    return db.queryForObject("""
        select t.price from orders o join trades t on t.order_id=o.id
        where o.portfolio=? and o.side=? order by t.at_time desc limit 1
        """, BigDecimal.class, id, opening.name());
  }

  public record PositionStats(long trades, BigDecimal purchasePrice, BigDecimal opening) {}

  public PositionStats stats(String id) {
    return db.queryForObject(
        """
        select count(*),
               (array_agg(t.price order by t.at_time desc) filter(where o.side='BUY'))[1],
               (select equity from history where portfolio=? and at_time<date_trunc('day',now(),'Europe/Samara') order by at_time desc limit 1)
        from orders o join trades t on t.order_id=o.id where o.portfolio=?
        """,
        (rs, n) -> new PositionStats(rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3)),
        id,
        id);
  }

  public record ModelCall(
      String portfolio,
      String model,
      String action,
      String reason,
      Double confidence,
      boolean review,
      Integer tokens,
      String verdict) {}

  public List<ModelCall> calls(Instant started) {
    return db.query(
        """
        select d.portfolio,d.model,d.details->>'action',d.details->>'reason',
        (d.details->>'confidence')::float8, (d.details->>'review')::boolean,d.tokens,d.verdict
        from decisions d join trading_cycles c on c.started_at=?
        where d.mode_id is distinct from 'MULTI_AGENT' and d.at_time>=c.started_at and d.at_time<coalesce(c.finished_at,
        (select min(started_at) from trading_cycles where started_at>c.started_at),c.next_at,now())
        and
        """
            + SCOPE
            + " order by d.id",
        (rs, n) ->
            new ModelCall(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getObject(5, Double.class),
                rs.getBoolean(6),
                rs.getObject(7, Integer.class),
                rs.getString(8)),
        Timestamp.from(started),
        experiments());
  }

  public record Usage(String model, long requests, long today, long total, long missing) {}

  public List<Usage> usage() {
    return db.query(
        """
        select model,count(*),coalesce(sum(tokens) filter(where coalesce(accounted_at,at_time)>=date_trunc('day',statement_timestamp(),'Europe/Moscow')),0),
        coalesce(sum(tokens),0),count(*) filter(where tokens is null) from decisions where
        """
            + SCOPE
            + " group by model order by model",
        (rs, n) ->
            new Usage(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)),
        experiments());
  }

  public record Contact(Instant time, boolean responded) {}

  public Optional<Contact> lastContact() {
    return db
        .query(
            "select at_time,tokens is not null from decisions where "
                + SCOPE
                + " order by id desc limit 1",
            (rs, n) -> new Contact(rs.getTimestamp(1).toInstant(), rs.getBoolean(2)),
            experiments())
        .stream()
        .findFirst();
  }

  public int pending() {
    return db.queryForObject(
        "select count(*) from orders where status='PENDING' and " + SCOPE,
        Integer.class,
        experiments());
  }
}
