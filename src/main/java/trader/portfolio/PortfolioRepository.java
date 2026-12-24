package trader.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.client.JsonWriter;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Side;

@Repository
public class PortfolioRepository {
  private final JdbcTemplate db;
  private final ObjectMapper mapper;

  public PortfolioRepository(JdbcTemplate db, ObjectMapper mapper) {
    this.db = db;
    this.mapper = mapper;
  }

  public void configure(TradingProperties options) {
    String config = JsonWriter.write(mapper, options);
    db.update(
        "update settings set running=false,config=?::jsonb where config is distinct from ?::jsonb",
        config,
        config);
  }

  public boolean running() {
    return db.queryForObject("select running from settings", Boolean.class);
  }

  public void init(String id, double initial) {
    db.update(
        "insert into portfolios values(?,?::jsonb) on conflict do nothing",
        id,
        JsonWriter.write(mapper, new Portfolio(initial)));
  }

  public Portfolio load(String id) {
    try {
      return mapper.readValue(
          db.queryForObject("select state from portfolios where id=?", String.class, id),
          Portfolio.class);
    } catch (Exception e) {
      throw new IllegalStateException("Ошибка чтения портфеля " + id, e);
    }
  }

  public record PendingOrder(UUID key, Side side, double quantity) {}

  public Optional<PendingOrder> pending(String id) {
    return db
        .query(
            "select id,side,quantity from orders where portfolio=? and status='PENDING'",
            (r, i) ->
                new PendingOrder(
                    r.getObject(1, UUID.class), Side.valueOf(r.getString(2)), r.getDouble(3)),
            id)
        .stream()
        .findFirst();
  }

  @Transactional
  public boolean reserve(String id, Portfolio portfolio, PendingOrder order, boolean offlineDemo) {
    if (!offlineDemo
        && !db.queryForObject("select running from settings for update", Boolean.class))
      return false;
    if (db.update(
            "insert into orders values(?,?,?,?,?,'PENDING',now()) on conflict do nothing",
            order.key,
            id,
            portfolio.candle(),
            order.side.name(),
            order.quantity)
        == 0) return false;
    save(id, portfolio);
    return true;
  }

  @Transactional
  public void save(String id, Portfolio portfolio) {
    db.update(
        "update portfolios set state=?::jsonb where id=?", JsonWriter.write(mapper, portfolio), id);
    db.update("insert into history(portfolio,equity) values(?,?)", id, portfolio.equity());
  }

  @Transactional
  public void settle(String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    if (!Double.isFinite(fill.qty()) || fill.qty() > order.quantity + 1e-10 || fill.qty() < 0)
      throw new IllegalStateException();
    boolean filled = fill.qty() > 0;
    if (db.update(
            "update orders set status=? where id=? and status='PENDING'",
            filled ? "FILLED" : "CANCELLED",
            order.key)
        != 1) throw new IllegalStateException();
    if (filled) {
      portfolio.apply(order.side, fill);
      db.update(
          "insert into trades values(?,now(),?,?,?)",
          order.key,
          fill.qty(),
          fill.price(),
          fill.fee());
      save(id, portfolio);
    }
  }
}
