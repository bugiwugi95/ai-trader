package trader.portfolio.repository;

import static trader.AiTraderApplication.INSTANCE;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.client.JsonWriter;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.client.MarketDataProvider.Quote;
import trader.portfolio.model.Portfolio;
import trader.shadow.model.TradingPlan;

@Repository
public class PortfolioRepository {
  private final JdbcTemplate db;
  private final ObjectMapper mapper;

  @org.springframework.beans.factory.annotation.Value("${agent.multi-paper:false}")
  private boolean multiPaper;

  public PortfolioRepository(JdbcTemplate db, ObjectMapper mapper) {
    this.db = db;
    this.mapper = mapper;
  }

  public void configure(TradingProperties options) {
    String config = JsonWriter.write(mapper, options);
    db.update(
        """
        update settings set owner_id=?,generation=generation+1,
          running=running and config is not distinct from ?::jsonb,config=?::jsonb,multi_paper=?
        where id=1
        """,
        INSTANCE,
        config,
        config,
        multiPaper);
  }

  public boolean ownsEngine() {
    return db.queryForObject("select owner_id=? from settings where id=1", Boolean.class, INSTANCE);
  }

  public boolean running() {
    return db.queryForObject("select running from settings", Boolean.class);
  }

  public boolean algoDisabled() {
    return db.queryForObject("select not algo_enabled or halted from settings where id=1", Boolean.class);
  }

  public boolean shadowRunning() {
    return db.queryForObject(
        "select running and shadow_enabled and not halted from settings where id=1", Boolean.class);
  }

  public boolean halted() {
    return db.queryForObject("select halted from settings where id=1", Boolean.class);
  }

  public List<String> openOrPending() {
    return db.queryForList(
        """
        select id from portfolios where (state->>'qty')::numeric > 0
        union select portfolio from orders where status='PENDING'
        """, String.class);
  }

  public boolean managedPosition(String id) {
    return db.queryForObject(
        """
        select exists(select from portfolios where id=? and mode_id='MULTI_AGENT'
          and state->>'positionPlan' is not null and (state->>'qty')::numeric>0)
        """,
        Boolean.class,
        id);
  }

  public void init(String id, double initial) {
    init(id, initial, null);
  }

  public void init(String id, double initial, Mode mode) {
    db.update(
        """
        insert into portfolios(id,state,mode_id) values(?,?::jsonb,?)
        on conflict(id) do update set mode_id=excluded.mode_id
        where portfolios.mode_id is null and excluded.mode_id is not null
        """,
        id,
        JsonWriter.write(mapper, new Portfolio(initial)),
        mode == null ? null : mode.name());
  }

  public Portfolio load(String id) {
    return db.queryForObject(
        """
        select state,revision,generation from portfolios cross join settings
        where portfolios.id=? and settings.id=1
        """,
        (rs, i) -> {
          try {
            Portfolio p = mapper.readValue(rs.getString(1), Portfolio.class);
            p.restoreVersion(rs.getLong(2), rs.getLong(3));
            return p;
          } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Ошибка чтения портфеля " + id, e);
          }
        },
        id);
  }

  public record PendingOrder(
      UUID key,
      Side side,
      double quantity,
      UUID snapshot,
      BigDecimal analysisPrice,
      Instant deadline) {
    public PendingOrder(UUID key, Side side, double quantity) {
      this(key, side, quantity, null, null, Instant.now().plusSeconds(60));
    }
  }

  public Optional<PendingOrder> pending(String id) {
    return db
        .query(
            "select id,side,quantity,snapshot_id,analysis_price,"
                + "case when submitted_by=? and submitted_generation=(select generation from settings where id=1)"
                + " then valid_until end from orders where portfolio=? and status='PENDING'",
            (r, i) ->
                new PendingOrder(
                    r.getObject(1, UUID.class),
                    Side.valueOf(r.getString(2)),
                    r.getDouble(3),
                    r.getObject(4, UUID.class),
                    r.getBigDecimal(5),
                    r.getTimestamp(6) == null ? Instant.EPOCH : r.getTimestamp(6).toInstant()),
            INSTANCE,
            id)
        .stream()
        .findFirst();
  }

  @Transactional
  public boolean reserve(
      String id, Portfolio portfolio, PendingOrder order, boolean allowWhileStopped) {
    if (order.side == Side.HOLD
        || !Double.isFinite(order.quantity)
        || order.quantity <= 0
        || (order.side == Side.BUY
            ? portfolio.qty().signum() != 0
            : BigDecimal.valueOf(order.quantity).compareTo(portfolio.qty()) > 0)) return false;
    if (!db.queryForObject(
        """
        select not halted and ((running and algo_enabled) or ?) and generation=? and owner_id=? from settings where id=1 for update
        """,
        Boolean.class,
        allowWhileStopped,
        portfolio.generation(),
        INSTANCE)) return false;
    if (db.queryForObject("select revision from portfolios where id=? for update", Long.class, id)
        != portfolio.revision()) return false;
    if (db.update(
            """
        insert into orders(id,portfolio,candle,side,quantity,status,snapshot_id,analysis_price,
                           execution_quote,strategy_version,valid_until,submitted_by,submitted_generation)
        select ?,?,?,?,?,'PENDING',?,?,?,'1',?,?,? where clock_timestamp() < ?
        on conflict do nothing
        """,
            order.key,
            id,
            portfolio.candle(),
            order.side.name(),
            order.quantity,
            order.snapshot,
            order.analysisPrice,
            portfolio.mark(),
            java.sql.Timestamp.from(order.deadline),
            INSTANCE,
            portfolio.generation(),
            java.sql.Timestamp.from(order.deadline))
        == 0) return false;
    save(id, portfolio);
    return true;
  }

  @Transactional
  public void claim(String id, Portfolio portfolio, boolean offline) {
    if (!db.queryForObject(
        "select owner_id=? and generation=? and not halted and ((running and algo_enabled) or ?)"
            + " from settings where id=1 for update",
        Boolean.class,
        INSTANCE,
        portfolio.generation(),
        offline)) throw new IllegalStateException("Движок перезапущен");
    if (pending(id).isPresent()) throw new IllegalStateException("Заявка на сверке");
    save(id, portfolio);
  }

  private void save(String id, Portfolio portfolio) {
    if (db.update(
            """
        update portfolios set state=?::jsonb,revision=revision+1 where id=? and revision=?
        """,
            JsonWriter.write(mapper, portfolio),
            id,
            portfolio.revision())
        != 1) throw new IllegalStateException("Портфель изменился");
    portfolio.saved();
    db.update("insert into history(portfolio,equity) values(?,?)", id, portfolio.equity());
  }

  @Transactional
  public void markPaper(String id, Portfolio account) {
    db.update(
        """
        update portfolios set state=?::jsonb,revision=revision+1 where id=? and revision=?
          and mode_id='MULTI_AGENT' and exists(select from settings where owner_id=? and generation=?)
        """,
        JsonWriter.write(mapper, account),
        id,
        account.revision(),
        INSTANCE,
        account.generation());
  }

  // Local paper fills have no external side effect. Commit the intent, fill, plan and balance
  // together.
  @Transactional
  public boolean executePlan(
      String id,
      Portfolio account,
      TradingPlan plan,
      Quote quote,
      Portfolio.OrderFill fill,
      String protection,
      java.util.function.BooleanSupplier recheck) {
    var p = plan.proposal();
    boolean protective = protection != null;
    var action = protective ? TradeAction.CLOSE : p.action();
    boolean close = action == TradeAction.CLOSE;
    if (invalidPaperFill(account, plan, quote, fill, action, protective)) return false;
    if (!lockPaperState(id, account, plan, close, protective)) return false;
    // Re-read the exact observations, admission, portfolio and quote after all lock waits.
    if (!protective && (recheck == null || !recheck.getAsBoolean())) return false;
    var deadline = quote.at().plusSeconds(60);
    if (!protective && plan.expires().isBefore(deadline)) deadline = plan.expires();
    if (!protective
        && db.update(
                """
        update shadow_plans set state='TRIGGERED',history=array_append(history,'TRIGGERED'),
          entered=?,entry=?,quantity=? where id=? and version=? and generation=? and state='ACTIVE'
          and plan=?::jsonb and review->>'verdict'='APPROVE' and activated<? and clock_timestamp()<?
        """,
                Timestamp.from(quote.at()),
                account.mark(),
                fill.qty(),
                plan.id(),
                plan.version(),
                account.generation(),
                JsonWriter.write(mapper, plan),
                Timestamp.from(quote.at()),
                Timestamp.from(deadline))
            != 1) return false;
    UUID key =
        protective
            ? UUID.nameUUIDFromBytes(
                ("protect:" + plan.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            : plan.id();
    UUID position = close ? account.positionPlan() : plan.id();
    boolean shortLeg = close ? account.shorted() : action == TradeAction.OPEN_SHORT;
    var side = shortLeg != close ? Side.SELL : Side.BUY;
    var before = account.realized();
    account.apply(action, fill);
    if (!close) account.opened(position, quote.at().toEpochMilli());
    var net = close ? account.realized().subtract(before) : null;
    if (db.update(
            """
        insert into orders(id,portfolio,candle,side,quantity,status,snapshot_id,analysis_price,
          execution_quote,strategy_version,valid_until,submitted_by,plan_id,position_plan,short_leg,realized,exit_reason,at_time)
        select ?,?,?,?,?,'FILLED',?,(facts#>>'{market,quote,price}')::numeric,?,?,?,?,?,?,?,?,?,clock_timestamp()
        from agent_memory where snapshot=? and role='TRADER' and clock_timestamp()<?
        """,
            key,
            id,
            quote.at().getEpochSecond(),
            side.name(),
            fill.qty(),
            plan.snapshot(),
            account.mark(),
            plan.decision() != null ? "ULTRA" : p.spec().id() + "@" + p.spec().version(),
            Timestamp.from(deadline),
            INSTANCE,
            protective ? null : plan.id(),
            position,
            shortLeg,
            net,
            close ? protective ? protection : "PLAN" : null,
            plan.snapshot(),
            Timestamp.from(deadline))
        != 1) throw new IllegalStateException("Нет снимка или истекла котировка");
    recordFill(id, account, key, fill);
    if (!protective
        && db.update(
                """
        update shadow_plans set state='EXECUTED',history=array_append(history,'EXECUTED'),
          finished=clock_timestamp(),net=?,reason='PAPER' where id=? and state='TRIGGERED'
        """,
                net,
                plan.id())
            != 1) throw new IllegalStateException();
    return true;
  }

  private static boolean invalidPaperFill(
      Portfolio account,
      TradingPlan plan,
      Quote quote,
      Portfolio.OrderFill fill,
      TradeAction action,
      boolean protective) {
    boolean close = action == TradeAction.CLOSE;
    return !plan.paper()
        || action == TradeAction.HOLD
        || !Double.isFinite(fill.qty())
        || fill.qty() <= 0
        || fill.qty() % Market.STOCK.step() != 0
        || (!protective && !plan.proposal().includes(account.mark()))
        || close != (account.qty().signum() > 0)
        || account.mark().compareTo(BigDecimal.valueOf(quote.price())) != 0
        || close
            && (account.positionPlan() == null
                || account.qty().compareTo(BigDecimal.valueOf(fill.qty())) != 0)
        || protective && !plan.id().equals(account.positionPlan());
  }

  private boolean lockPaperState(
      String id, Portfolio account, TradingPlan plan, boolean close, boolean protective) {
    if (!db.queryForObject(
        """
        select not halted and (? or (running and shadow_enabled and multi_paper)) and owner_id=? and generation=? from settings where id=1 for update
        """,
        Boolean.class,
        protective,
        INSTANCE,
        account.generation())) return false;
    if (!db.queryForObject(
            """
        select mode_id='MULTI_AGENT' and revision=?
          and (state->>'positionPlan')::uuid is not distinct from ?::uuid
          and (state->>'qty')::numeric=? and (state->>'cash')::numeric=?
        from portfolios where id=? for update
        """,
            Boolean.class,
            account.revision(),
            account.positionPlan(),
            account.qty(),
            account.cash(),
            id)
        || pending(id).isPresent()) return false;
    if (plan.decision() != null) return plan.paper() && plan.decision().safe(plan.limits());
    return close || lockAdmission(plan);
  }

  private boolean lockAdmission(TradingPlan plan) {
    var p = plan.proposal();
    if (!db.queryForObject(
        """
        select admission<>'BLOCKED' from strategy_versions where strategy_id=? and version=? for share
        """,
        Boolean.class,
        p.spec().id().name(),
        p.spec().version())) return false;
    if (plan.evidenceId() == 0 && plan.confirmationId() == 0)
      return plan.paper() && p.spec().paperBaseline(p.frame()) && p.action() == p.spec().action();
    return db.queryForList(
                """
        select b.id from backtest_results b join research_hypotheses h on h.id=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        join agent_experiments x on x.hypothesis=h.id
        join agent_memory a on a.snapshot=x.snapshot and a.role=x.role
        where b.id in (?,?) and b.strategy_id=? and b.version=?
          and b.review_status='VALIDATED' and h.review_status='VALIDATED'
          and a.trust='HYPOTHESIS' and a.expires>clock_timestamp() and a.available<=clock_timestamp()
          and b.parameters#>>'{range,phase}'='OUT_OF_SAMPLE' and d.source='TINVEST:SBER' and d.symbol='SBER'
          and (b.metrics->>'profit')::numeric>0 and d.timeframe=?
          and (b.windows->?::text->>'profit')::numeric>0
          and b.parameters->'spec'=?::jsonb and a.dataset=d.digest and x.step=4
        order by b.id for share of b,h,d,x,a
        """,
                Long.class,
                plan.evidenceId(),
                plan.confirmationId(),
                p.spec().id().name(),
                p.spec().version(),
                p.frame().name(),
                Integer.toString(p.hourMsk()),
                JsonWriter.write(mapper, p.spec()))
            .size()
        == 2;
  }

  private void recordFill(String id, Portfolio portfolio, UUID key, Portfolio.OrderFill fill) {
    db.update(
        "insert into trades values(?,clock_timestamp(),?,?,?)",
        key,
        fill.qty(),
        fill.price(),
        fill.fee());
    save(id, portfolio);
  }

  @Transactional
  public void settlePaper(
      String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    if (!db.queryForObject(
        """
        select not halted and (algo_enabled or o.side='SELL') and coalesce(submitted_by=owner_id and owner_id=? and submitted_generation=generation and generation=? and valid_until>clock_timestamp(),false)
        from orders o cross join settings s where o.id=? and s.id=1 for update of s,o
        """,
        Boolean.class,
        INSTANCE,
        portfolio.generation(),
        order.key)) throw new IllegalStateException("Истёк срок исполнения");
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
            order.key,
            id,
            order.side.name(),
            order.quantity)
        != 1) throw new IllegalStateException();
    if (filled) {
      portfolio.apply(order.side, fill);
      if (order.side == Side.BUY) portfolio.recordOpeningTime(System.currentTimeMillis());
      recordFill(id, portfolio, order.key, fill);
    }
  }
}
