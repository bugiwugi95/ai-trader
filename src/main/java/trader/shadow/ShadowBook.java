package trader.shadow;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.AiTraderApplication;
import trader.broker.PaperTradingService;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.SberMarket;
import trader.portfolio.*;
import trader.research.*;
import trader.research.StrategyRegistry.*;
import trader.risk.RiskService;
import trader.shadow.AgentMemory.*;
import trader.shadow.TradingPlan.*;

import static trader.shadow.TradingPlan.State.*;

@Component
record ShadowBook(AgentMemory memory, TradingProperties settings, PortfolioRepository portfolios,
    ResearchRepository registry, SberMarket market, RiskService risk, PaperTradingService paper) {
  private static final String LIVE = "state in ('DRAFT','REVIEW','APPROVED','ACTIVE','TRIGGERED')";
  private static final String OWNER = """
       and exists(select from settings s where s.running and s.owner_id=? and s.generation=shadow_plans.generation)
      """;

  record Live(TradingPlan plan, State state, Instant activated, Instant entered, BigDecimal entry,
      double quantity, Snapshot original) {}

  String portfolio() { return settings.id(Market.STOCK,Mode.MULTI_AGENT); }

  Snapshot snapshot(String event) {
    long generation = memory.generation();
    var now = Instant.now();
    var view = market.view(now);
    var p = portfolios.load(portfolio());
    p.update(view.quote().price(),now.atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
    return new Snapshot(UUID.randomUUID(),now,generation,event,view,p);
  }

  Limits limits() {
    return new Limits(settings.position(),settings.dailyLoss(),settings.drawdown(),settings.stopLoss(),
        settings.takeProfit(),settings.fee(),settings.slippage());
  }

  List<Evidence> candidates(Snapshot s) {
    var regime = memory.observation().map(Agents.Observation::regime).orElse(Regime.UNKNOWN);
    return memory.evidence().stream().filter(e -> {
      var d = StrategyRegistry.definition(e.spec().id(),e.spec().version());
      return d.directions().contains(PositionSide.LONG) && d.regimes().contains(regime)
          && d.frames().contains(e.frame()) && s.market().frames().containsKey(e.frame())
          && e.profit().signum()>0 && e.trades()>0
          && e.drawdown().doubleValue() < settings.drawdown()*100;
    }).toList();
  }

  private boolean allowed(Snapshot s, TradingPlan plan) {
    var p = plan.proposal();
    registry.checkResearch(List.of(p.spec()));
    if (!plan.limits().equals(limits()) || plan.maxExecutions()!=1 || !"SBER".equals(plan.symbol())
        || market.invalidatedAfter(s.captured()) || s.generation()!=memory.generation()
        || !s.market().frames().containsKey(p.frame()) || portfolios.pending(portfolio()).isPresent()) return false;
    var current = portfolios.load(portfolio());
    if (current.cash().compareTo(s.portfolio().cash())!=0 || current.qty().compareTo(s.portfolio().qty())!=0) return false;
    if (p.action()==TradeAction.HOLD) return true;
    if (candidates(s).stream().noneMatch(e -> e.result()==plan.evidenceId()
        && e.spec().equals(p.spec()) && e.frame()==p.frame())) return false;
    return p.action()==TradeAction.CLOSE ? current.qty().signum()>0
        : p.action()==TradeAction.OPEN_LONG && current.qty().signum()==0 && risk.limit(s.portfolio()).isEmpty();
  }

  void propose(Snapshot s, Agents agents) throws Exception {
    var tests = candidates(s);
    var proposal = agents.plan(s,Map.of("candidates",tests,"fallback","NO_TRADE",
        "limits",limits(),"lite",memory.observation().stream().toList()));
    var spec = proposal.spec();
    var d = StrategyRegistry.definition(spec.id(),spec.version());
    long version = memory.db().queryForObject("select nextval('shadow_version')",Long.class);
    long evidence = tests.stream().filter(e -> e.spec().equals(spec) && e.frame()==proposal.frame())
        .mapToLong(Evidence::result).findFirst().orElse(0);
    var plan = new TradingPlan(UUID.randomUUID(),version,s.id(),"SBER",proposal,evidence,d.entry(),d.exit(),
        d.cancel(),s.captured().plusSeconds(proposal.seconds()),limits(),1);
    if (memory.db().update("""
        insert into shadow_plans(id,version,snapshot,generation,plan,state)
        select ?,?,?,?,?::jsonb,'DRAFT' from settings where owner_id=? and running and generation=?
        on conflict do nothing
        """,plan.id(),version,s.id(),s.generation(),memory.json(plan),AiTraderApplication.INSTANCE,s.generation())!=1)
      return;
    try {
      if (!validReview(s,plan)) {
        end(plan,REJECTED,"JAVA");
        return;
      }
      if (!advance(plan,DRAFT,REVIEW,null)) return;
      var review = agents.review(s,plan,tests);
      if (review.verdict()!=Verdict.APPROVE) {
        advance(plan,REVIEW,REJECTED,review);
        return;
      }
      if (!advance(plan,REVIEW,APPROVED,review)) return;
      if (!validReview(s,plan)) end(plan,INVALIDATED,"STALE");
      else if (advance(plan,APPROVED,ACTIVE,null) && proposal.action()==TradeAction.HOLD)
        end(plan,CANCELLED,"NO_TRADE");
    } catch (Exception e) {
      end(plan,REJECTED,"REVIEW_FAILED");
      throw e;
    }
  }

  private boolean validReview(Snapshot s, TradingPlan plan) {
    Instant now = Instant.now();
    var frame = plan.proposal().frame();
    return now.isBefore(plan.expires()) && now.isBefore(s.market().quote().at().plusSeconds(60))
        && Objects.equals(market.view(now).starts().get(frame),s.market().starts().get(frame))
        && allowed(s,plan);
  }

  private boolean advance(TradingPlan p, State from, State to, Review review) {
    return memory.db().update("""
        update shadow_plans set state=?,history=array_append(history,?::text),
          review=coalesce(?::jsonb,review),reason=?,activated=case when ?='ACTIVE' then clock_timestamp() end,
          finished=case when ?='REJECTED' then clock_timestamp() end
        where id=? and version=? and state=? and plan=?::jsonb
        """ + OWNER,to.name(),to.name(),review==null ? null : memory.json(review),
        to==REJECTED ? review.reason().name() : null,to.name(),to.name(),p.id(),p.version(),from.name(),
        memory.json(p),AiTraderApplication.INSTANCE)==1;
  }

  void end(TradingPlan p, State state, String reason) {
    memory.db().update("""
        update shadow_plans set state=?,history=array_append(history,?::text),reason=?,finished=clock_timestamp()
        where id=? and version=? and
        """ + LIVE + OWNER,state.name(),state.name(),reason,p.id(),p.version(),AiTraderApplication.INSTANCE);
  }

  void recover() {
    memory.db().update("""
        update shadow_plans p set state='INVALIDATED',history=array_append(history,'INVALIDATED'),
          reason='RESTART_OR_STOP',finished=clock_timestamp() from settings s where s.owner_id=?
          and (not s.running or s.generation<>p.generation) and
        """ + LIVE,AiTraderApplication.INSTANCE);
    memory.db().update("""
        update agent_memory a set trust='REJECTED',reason='INTERRUPTED',available=clock_timestamp()
        from settings s where s.owner_id=? and trust='PENDING' and (not s.running or s.generation<>a.generation)
        """,AiTraderApplication.INSTANCE);
  }

  Optional<Live> live() {
    return memory.db().query("""
        select plan,state,activated,entered,entry,quantity,facts from shadow_plans
        join agent_memory using(snapshot) where role='TRADER' and
        """ + LIVE,(rs,i) -> new Live(memory.read(rs.getString(1),TradingPlan.class),
            State.valueOf(rs.getString(2)),rs.getObject(3,OffsetDateTime.class)==null ? null : rs.getTimestamp(3).toInstant(),
            rs.getTimestamp(4)==null ? null : rs.getTimestamp(4).toInstant(),rs.getBigDecimal(5),
            rs.getDouble(6),memory.read(rs.getString(7),Snapshot.class))).stream().findFirst();
  }

  void tick(Live live, Instant now) {
    var plan = live.plan();
    var p = plan.proposal();
    if (live.state()!=ACTIVE && live.state()!=TRIGGERED) {
      if (!now.isBefore(plan.expires())) end(plan,INVALIDATED,"REVIEW_TIMEOUT");
      return;
    }
    var q = market.view(now).quote();
    if (live.state()==TRIGGERED && now.isAfter(plan.expires().plusSeconds(60))) {
      end(plan,EXPIRED,"MISSING_EXIT");
      return;
    }
    if (market.invalidatedAfter(live.original().captured())) {
      end(plan,INVALIDATED,"DATA_GAP");
      return;
    }
    boolean expired = !now.isBefore(plan.expires());
    var price = BigDecimal.valueOf(q.price());
    if (live.state()==ACTIVE) {
      if (expired) { end(plan,EXPIRED,"TTL"); return; }
      if (!allowed(live.original(),plan)) { end(plan,INVALIDATED,"ADMISSION"); return; }
      if (!q.at().isAfter(live.activated()) || !p.includes(price) || p.action()==TradeAction.HOLD) return;
      var account = portfolios.load(portfolio());
      account.update(q.price(),now.atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
      var side = p.action()==TradeAction.CLOSE ? Side.SELL : Side.BUY;
      double qty = risk.size(account,Market.STOCK,side);
      if (qty<=0 || market.signal(p.frame(),p.spec(),now)!=side) return;
      memory.db().update("""
          update shadow_plans set state='TRIGGERED',history=array_append(history,'TRIGGERED'),
            entered=?,entry=?,quantity=? where id=? and version=? and state='ACTIVE'
            and plan=?::jsonb and review->>'verdict'='APPROVE'
          """ + OWNER,Timestamp.from(q.at()),price,qty,plan.id(),plan.version(),memory.json(plan),AiTraderApplication.INSTANCE);
      return;
    }
    if (p.action()!=TradeAction.CLOSE && !q.at().isAfter(live.entered())) {
      if (expired) end(plan,EXPIRED,"NO_EXIT_QUOTE");
      return;
    }
    var account = memory.read(memory.json(live.original().portfolio()),Portfolio.class);
    boolean close = p.action()==TradeAction.CLOSE;
    if (!close) account.apply(Side.BUY,paper.execute(Side.BUY,live.quantity(),live.entry()));
    account.update(q.price(),now.atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
    String reason = risk.limit(account);
    if (close) reason = "CLOSE";
    else if (reason.isEmpty() && expired) reason = "TTL";
    else if (reason.isEmpty() && market.signal(p.frame(),p.spec(),now)==Side.SELL) reason = "SIGNAL";
    if (reason.isEmpty()) return;
    var exit = close ? live.entry() : price;
    var sell = paper.execute(Side.SELL,live.quantity(),exit);
    var net = sell.price().subtract(account.entry()).multiply(BigDecimal.valueOf(live.quantity())).subtract(sell.fee());
    memory.db().update("""
        update shadow_plans set state='EXECUTED',history=array_append(history,'EXECUTED'),
          finished=?,exit_price=?,net=?,reason=? where id=? and version=? and state='TRIGGERED' and plan=?::jsonb
        """ + OWNER,Timestamp.from(q.at()),exit,net,reason,plan.id(),plan.version(),memory.json(plan),AiTraderApplication.INSTANCE);
  }
}
