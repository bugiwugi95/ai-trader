package trader.portfolio;

import static trader.AiTraderApplication.INSTANCE;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.time.Instant;
import java.math.BigDecimal;
import trader.config.TradingProperties.Mode;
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
    db.update("""
        update settings set owner_id=?,generation=generation+1,
          running=running and config is not distinct from ?::jsonb,config=?::jsonb
        where id=1
        """, INSTANCE, config, config);
  }

  public boolean ownsEngine() {
    return db.queryForObject("select owner_id=? from settings where id=1", Boolean.class, INSTANCE);
  }

  public boolean running() {
    return db.queryForObject("select running from settings", Boolean.class);
  }

  public void init(String id, double initial) {
    init(id, initial, null);
  }

  public void init(String id, double initial, Mode mode) {
    db.update("""
        insert into portfolios(id,state,mode_id) values(?,?::jsonb,?)
        on conflict(id) do update set mode_id=excluded.mode_id
        where portfolios.mode_id is null and excluded.mode_id is not null
        """, id, JsonWriter.write(mapper, new Portfolio(initial)), mode == null ? null : mode.name());
  }

  public Portfolio load(String id) {
    return db.queryForObject("""
        select state,revision,generation from portfolios cross join settings
        where portfolios.id=? and settings.id=1
        """, (rs, i) -> {
      try {
        Portfolio p = mapper.readValue(rs.getString(1), Portfolio.class);
        p.revision = rs.getLong(2);
        p.generation = rs.getLong(3);
        return p;
      } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
        throw new IllegalStateException("Ошибка чтения портфеля " + id, e);
      }
    }, id);
  }

  public record PendingOrder(UUID key, Side side, double quantity, UUID snapshot,
      BigDecimal analysisPrice, Instant deadline) {
    public PendingOrder(UUID key, Side side, double quantity) {
      this(key, side, quantity, null, null, Instant.now().plusSeconds(60));
    }
  }

  public Optional<PendingOrder> pending(String id) {
    return db
        .query(
            "select id,side,quantity,snapshot_id,analysis_price,"
                + "case when submitted_by=? then valid_until end from orders where portfolio=? and status='PENDING'",
            (r, i) ->
                new PendingOrder(
                    r.getObject(1, UUID.class), Side.valueOf(r.getString(2)), r.getDouble(3),
                    r.getObject(4, UUID.class), r.getBigDecimal(5),
                    r.getTimestamp(6) == null ? Instant.EPOCH : r.getTimestamp(6).toInstant()),
            INSTANCE, id)
        .stream()
        .findFirst();
  }

  @Transactional
  public boolean reserve(String id, Portfolio portfolio, PendingOrder order, boolean offlineDemo) {
    if (order.side == Side.HOLD || !Double.isFinite(order.quantity) || order.quantity <= 0
        || (order.side == Side.BUY ? portfolio.qty().signum() != 0
            : BigDecimal.valueOf(order.quantity).compareTo(portfolio.qty()) > 0))
      return false;
    if (!db.queryForObject("""
        select (running or ?) and generation=? and owner_id=? from settings where id=1 for update
        """, Boolean.class, offlineDemo, portfolio.generation, INSTANCE)) return false;
    if (db.queryForObject("select revision from portfolios where id=? for update", Long.class, id)
        != portfolio.revision) return false;
    if (db.update("""
        insert into orders(id,portfolio,candle,side,quantity,status,snapshot_id,analysis_price,
                           execution_quote,strategy_version,valid_until,submitted_by)
        select ?,?,?,?,?,'PENDING',?,?,?,'1',?,? where clock_timestamp() < ?
        on conflict do nothing
        """, order.key, id, portfolio.candle(), order.side.name(), order.quantity,
        order.snapshot, order.analysisPrice, portfolio.mark(), java.sql.Timestamp.from(order.deadline),
        INSTANCE, java.sql.Timestamp.from(order.deadline))
        == 0) return false;
    save(id, portfolio);
    return true;
  }

  @Transactional
  public void claim(String id, Portfolio portfolio, boolean offline) {
    if (!db.queryForObject("select owner_id=? and generation=? and (running or ?)"
        + " from settings where id=1 for update", Boolean.class, INSTANCE, portfolio.generation, offline))
      throw new IllegalStateException("Движок перезапущен");
    if (pending(id).isPresent()) throw new IllegalStateException("Заявка на сверке");
    save(id, portfolio);
  }

  private void save(String id, Portfolio portfolio) {
    if (db.update("""
        update portfolios set state=?::jsonb,revision=revision+1 where id=? and revision=?
        """, JsonWriter.write(mapper, portfolio), id, portfolio.revision) != 1)
      throw new IllegalStateException("Портфель изменился");
    portfolio.revision++;
    db.update("insert into history(portfolio,equity) values(?,?)", id, portfolio.equity());
  }

  @Transactional
  public void settlePaper(String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    if (!db.queryForObject("""
        select coalesce(submitted_by=owner_id and owner_id=? and valid_until>clock_timestamp(),false)
        from orders o cross join settings s where o.id=? and s.id=1 for update of s,o
        """, Boolean.class, INSTANCE, order.key))
      throw new IllegalStateException("Истёк срок исполнения");
    settle(id, portfolio, order, fill);
  }

  @Transactional
  public void settle(String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    if (!Double.isFinite(fill.qty()) || fill.qty() > order.quantity + 1e-10 || fill.qty() < 0)
      throw new IllegalStateException();
    boolean filled = fill.qty() > 0;
    if (db.update(
            "update orders set status=? where id=? and status='PENDING' and portfolio=? and side=? and quantity=?",
            filled ? "FILLED" : "CANCELLED",
            order.key, id, order.side.name(), order.quantity)
        != 1) throw new IllegalStateException();
    if (filled) {
      portfolio.apply(order.side, fill);
      if (order.side == Side.BUY) portfolio.openedMillis = System.currentTimeMillis();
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
