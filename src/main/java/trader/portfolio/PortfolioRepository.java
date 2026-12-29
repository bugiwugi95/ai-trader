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
import trader.config.TradingProperties.*;
import trader.shadow.TradingPlan;
import java.sql.Timestamp;
import trader.market.MarketDataProvider.Quote;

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
    db.update("""
        update settings set owner_id=?,generation=generation+1,
          running=running and multi_paper=? and config is not distinct from ?::jsonb,config=?::jsonb,multi_paper=?
        where id=1
        """, INSTANCE, multiPaper, config, config, multiPaper);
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
  public void markPaper(String id, Portfolio account) {
    db.update("""
        update portfolios set state=?::jsonb,revision=revision+1 where id=? and revision=?
          and mode_id='MULTI_AGENT' and exists(select from settings where owner_id=? and generation=? and running)
        """,JsonWriter.write(mapper,account),id,account.revision,INSTANCE,account.generation);
  }

  // Local paper fills have no external side effect. Commit the intent, fill, plan and balance together.
  @Transactional
  public boolean executePlan(String id, Portfolio account, TradingPlan plan, Quote quote,
      Portfolio.OrderFill fill, String protection) {
    var p = plan.proposal();
    boolean protective = protection!=null;
    var action = protective ? TradeAction.CLOSE : p.action();
    boolean close = action==TradeAction.CLOSE;
    if (!plan.paper() || action==TradeAction.HOLD || !Double.isFinite(fill.qty()) || fill.qty()<=0
        || fill.qty()%Market.STOCK.step()!=0 || (!protective && !p.includes(account.mark())) || close!=(account.qty().signum()>0)
        || account.mark().compareTo(BigDecimal.valueOf(quote.price()))!=0
        || close && (account.positionPlan()==null || account.qty().compareTo(BigDecimal.valueOf(fill.qty()))!=0)
        || protective && !plan.id().equals(account.positionPlan())) return false;
    if (!db.queryForObject("""
        select running and multi_paper and owner_id=? and generation=? from settings where id=1 for update
        """,Boolean.class,INSTANCE,account.generation)) return false;
    if (!db.queryForObject("""
        select mode_id='MULTI_AGENT' and revision=? from portfolios where id=? for update
        """,Boolean.class,account.revision,id) || pending(id).isPresent()) return false;
    if (!close && !db.queryForObject("""
        select admission='APPROVED' from strategy_versions where strategy_id=? and version=? for share
        """,Boolean.class,p.spec().id().name(),p.spec().version())) return false;
    if (!close && db.queryForList("""
        select b.id from backtest_results b join research_hypotheses h on h.id=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        where b.id in (?,?) and b.review_status='VALIDATED' and h.review_status='VALIDATED'
          and b.parameters->'spec'=?::jsonb and d.source='TINVEST:SBER' and d.timeframe=?
          and b.parameters#>>'{range,phase}'='OUT_OF_SAMPLE' and (b.metrics->>'profit')::numeric>0
          and (b.windows->?::text->>'profit')::numeric>0 for share of b,h,d
        """,Long.class,plan.evidenceId(),plan.confirmationId(),JsonWriter.write(mapper,p.spec()),
        p.frame().name(),Integer.toString(p.hourMsk())).size()!=2) return false;
    var deadline = quote.at().plusSeconds(60);
    if (!protective && plan.expires().isBefore(deadline)) deadline = plan.expires();
    if (!protective && db.update("""
        update shadow_plans set state='TRIGGERED',history=array_append(history,'TRIGGERED'),
          entered=?,entry=?,quantity=? where id=? and version=? and generation=? and state='ACTIVE'
          and plan=?::jsonb and review->>'verdict'='APPROVE' and activated<? and clock_timestamp()<?
        """,Timestamp.from(quote.at()),account.mark(),fill.qty(),plan.id(),plan.version(),account.generation,
        JsonWriter.write(mapper,plan),Timestamp.from(quote.at()),Timestamp.from(deadline))!=1) return false;
    UUID key = protective ? UUID.nameUUIDFromBytes(("protect:"+plan.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8))
        : plan.id();
    UUID position = close ? account.positionPlan() : plan.id();
    boolean shortLeg = close ? account.shorted() : action==TradeAction.OPEN_SHORT;
    var side = shortLeg!=close ? Side.SELL : Side.BUY;
    var before = account.realized();
    account.apply(action,fill);
    if (!close) account.opened(position,quote.at().toEpochMilli());
    var net = close ? account.realized().subtract(before) : null;
    if (db.update("""
        insert into orders(id,portfolio,candle,side,quantity,status,snapshot_id,analysis_price,
          execution_quote,strategy_version,valid_until,submitted_by,plan_id,position_plan,short_leg,realized,exit_reason)
        select ?,?,?,?,?,'FILLED',?,(facts#>>'{market,quote,price}')::numeric,?,?,?,?,?,?,?,?,?
        from agent_memory where snapshot=? and role='TRADER' and clock_timestamp()<?
        """,key,id,quote.at().getEpochSecond(),side.name(),fill.qty(),plan.snapshot(),account.mark(),
        p.spec().id()+"@"+p.spec().version(),Timestamp.from(deadline),INSTANCE,protective ? null : plan.id(),
        position,shortLeg,net,close ? protective ? protection : "PLAN" : null,plan.snapshot(),Timestamp.from(deadline))!=1)
      throw new IllegalStateException("Нет снимка или истекла котировка");
    recordFill(id,account,key,fill);
    if (!protective && db.update("""
        update shadow_plans set state='EXECUTED',history=array_append(history,'EXECUTED'),
          finished=clock_timestamp(),net=?,reason='PAPER' where id=? and state='TRIGGERED'
        """,net,plan.id())!=1) throw new IllegalStateException();
    return true;
  }

  private void recordFill(String id, Portfolio portfolio, UUID key, Portfolio.OrderFill fill) {
    db.update("insert into trades values(?,clock_timestamp(),?,?,?)",key,fill.qty(),fill.price(),fill.fee());
    save(id,portfolio);
  }

  @Transactional
  public void settlePaper(String id, Portfolio portfolio, PendingOrder order, Portfolio.OrderFill fill) {
    if (!db.queryForObject("""
        select coalesce(submitted_by=owner_id and owner_id=? and generation=? and valid_until>clock_timestamp(),false)
        from orders o cross join settings s where o.id=? and s.id=1 for update of s,o
        """, Boolean.class, INSTANCE, portfolio.generation, order.key))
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
      recordFill(id,portfolio,order.key,fill);
    }
  }
}
