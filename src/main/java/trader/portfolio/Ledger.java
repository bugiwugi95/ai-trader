package trader.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.config.Options.Side;
import trader.config.Web;

@Repository
public class Ledger {
  private final JdbcTemplate db;
  private final ObjectMapper mapper;
  private final Web web;

  public Ledger(JdbcTemplate db, ObjectMapper mapper, Web web) {
    this.db = db;
    this.mapper = mapper;
    this.web = web;
  }

  public void configure(trader.config.Options options) {
    String config = web.json(options);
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
        web.json(new Book(initial)));
  }

  public Book load(String id) {
    try {
      return mapper.readValue(
          db.queryForObject("select state from portfolios where id=?", String.class, id),
          Book.class);
    } catch (Exception e) {
      throw new IllegalStateException("Ошибка чтения портфеля " + id, e);
    }
  }

  public record Pending(UUID key, Side side, double quantity) {}

  public Optional<Pending> pending(String id) {
    return db
        .query(
            "select id,side,quantity from orders where portfolio=? and status='PENDING'",
            (r, i) ->
                new Pending(
                    r.getObject(1, UUID.class), Side.valueOf(r.getString(2)), r.getDouble(3)),
            id)
        .stream()
        .findFirst();
  }

  @Transactional
  public boolean reserve(String id, Book b, Pending order, boolean offlineDemo) {
    if (!offlineDemo
        && !db.queryForObject("select running from settings for update", Boolean.class))
      return false;
    if (db.update(
            "insert into orders values(?,?,?,?,?,'PENDING',now()) on conflict do nothing",
            order.key,
            id,
            b.candle(),
            order.side.name(),
            order.quantity)
        == 0) return false;
    save(id, b);
    return true;
  }

  @Transactional
  public void save(String id, Book b) {
    db.update("update portfolios set state=?::jsonb where id=?", web.json(b), id);
    db.update("insert into history(portfolio,equity) values(?,?)", id, b.equity());
  }

  @Transactional
  public void settle(String id, Book b, Pending order, Book.Fill fill) {
    if (!Double.isFinite(fill.qty()) || fill.qty() > order.quantity + 1e-10 || fill.qty() < 0)
      throw new IllegalStateException();
    boolean filled = fill.qty() > 0;
    if (db.update(
            "update orders set status=? where id=? and status='PENDING'",
            filled ? "FILLED" : "CANCELLED",
            order.key)
        != 1) throw new IllegalStateException();
    if (filled) {
      b.apply(order.side, fill);
      db.update(
          "insert into trades values(?,now(),?,?,?)",
          order.key,
          fill.qty(),
          fill.price(),
          fill.fee());
      save(id, b);
    }
  }
}
