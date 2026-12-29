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
    ResearchRepository registry, SberMarket market, RiskService risk, PaperTradingService paper,
    @org.springframework.beans.factory.annotation.Value("${agent.multi-paper:false}") boolean paperMode) {
  private static final String LIVE = "state in ('DRAFT','REVIEW','APPROVED','ACTIVE','TRIGGERED')";
  private static final String OWNER = """
       and exists(select from settings s where s.running and s.owner_id=? and s.generation=shadow_plans.generation)
      """;

  private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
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

  private List<Evidence> candidates(Snapshot s, TradingPlan plan) {
    var regime = memory.observation().map(Agents.Observation::regime).orElse(Regime.UNKNOWN);
    var evidence = plan==null ? memory.evidence() : memory.evidence(plan.evidenceId(),plan.confirmationId());
    return evidence.stream().filter(e -> {
      var d = StrategyRegistry.definition(e.spec().id(),e.spec().version());
      return d.regimes().contains(regime) && (!paperMode || e.approved() && !e.hours().isEmpty())
          && d.frames().contains(e.frame()) && s.market().frames().containsKey(e.frame())
          && e.profit().signum()>0 && e.trades()>0
          && e.drawdown().doubleValue() < settings.drawdown()*100;
    }).toList();
  }

  private boolean matches(Evidence test,Proposal p) {
    return test.spec().equals(p.spec()) && test.frame()==p.frame()
        && (!paperMode || test.hours().contains(p.hourMsk()));
  }

  private static boolean independent(Evidence a,Evidence b) {
    return !a.dataset().equals(b.dataset()) && (!a.last().plusSeconds(a.frame().seconds()).isAfter(b.first())
        || !b.last().plusSeconds(b.frame().seconds()).isAfter(a.first()));
  }

  private boolean admitted(Snapshot s, TradingPlan plan) {
    var tests = candidates(s,plan).stream().filter(e -> matches(e,plan.proposal())).toList();
    return tests.stream().anyMatch(a -> a.result()==plan.evidenceId() && (!paperMode
        || tests.stream().anyMatch(b -> b.result()==plan.confirmationId() && independent(a,b))));
  }

  private TradingPlan opening(Portfolio account) {
    return memory.db().queryForObject("select plan from shadow_plans where id=? and state='EXECUTED'",
        (rs,i) -> memory.read(rs.getString(1),TradingPlan.class),account.positionPlan());
  }

  private boolean allowed(Snapshot s, TradingPlan plan) {
    var p = plan.proposal();
    if (plan.paper()!=paperMode) return false;
    if (p.action()!=TradeAction.CLOSE) registry.checkResearch(List.of(p.spec()));
    if (!plan.limits().equals(limits()) || plan.maxExecutions()!=1 || !"SBER".equals(plan.symbol())
        || market.invalidatedAfter(s.captured()) || s.generation()!=memory.generation()
        || !s.market().frames().containsKey(p.frame()) || portfolios.pending(portfolio()).isPresent()) return false;
    var current = portfolios.load(portfolio());
    if (current.cash().compareTo(s.portfolio().cash())!=0 || current.qty().compareTo(s.portfolio().qty())!=0) return false;
    if (p.action()==TradeAction.HOLD) return true;
    if (p.action()==TradeAction.CLOSE)
      return current.positionPlan()!=null && Objects.equals(current.positionPlan(),s.portfolio().positionPlan())
          && opening(current).proposal().spec().equals(p.spec());
    return current.qty().signum()==0 && risk.limit(s.portfolio()).isEmpty() && admitted(s,plan);
  }

  void propose(Snapshot s, Agents agents) throws Exception {
    var eligible = candidates(s,null);
    var tests = new ArrayList<Evidence>();
    for (var a : eligible) {
      if (tests.size()>=6) break;
      if (!paperMode) { tests.add(a); continue; }
      if (tests.contains(a)) continue;
      eligible.stream().filter(b -> a.spec().equals(b.spec()) && a.frame()==b.frame()
          && independent(a,b) && !Collections.disjoint(a.hours(),b.hours()))
          .findFirst().ifPresent(b -> { tests.add(a); tests.add(b); });
    }
    var proposal = agents.plan(s,Map.of("candidates",tests,"fallback","NO_TRADE",
        "paper",paperMode,"hourMsk",s.captured().atZone(MSK).getHour(),
        "open",s.portfolio().positionPlan()==null ? List.of() : List.of(opening(s.portfolio()).proposal()),
        "limits",limits(),"lite",memory.observation().stream().toList()));
    var spec = proposal.spec();
    var d = StrategyRegistry.definition(spec.id(),spec.version());
    long version = memory.db().queryForObject("select nextval('shadow_version')",Long.class);
    var matches = tests.stream().filter(e -> matches(e,proposal)).toList();
    long evidence = matches.isEmpty() ? 0 : matches.getFirst().result();
    long confirmation = 0;
    for (var a : matches) {
      var other = matches.stream().filter(b -> independent(a,b)).findFirst();
      if (other.isPresent()) {
        evidence = a.result();
        confirmation = other.get().result();
        break;
      }
    }
    var plan = new TradingPlan(UUID.randomUUID(),version,s.id(),"SBER",proposal,evidence,confirmation,d.entry(),d.exit(),
        d.cancel(),s.captured().plusSeconds(proposal.seconds()),limits(),1,paperMode);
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
      var fresh = snapshot("REVIEW");
      if (!Objects.equals(fresh.market().starts().get(proposal.frame()),s.market().starts().get(proposal.frame()))
          || !allowed(s,plan)) { end(plan,INVALIDATED,"SNAPSHOT_CHANGED"); return; }
      if (fresh.generation()!=s.generation()) { end(plan,INVALIDATED,"GENERATION"); return; }
      var review = agents.review(fresh,plan,tests);
      if (review.verdict()!=Verdict.APPROVE) {
        advance(plan,REVIEW,REJECTED,review);
        return;
      }
      if (!advance(plan,REVIEW,APPROVED,review)) return;
      if (!allowed(s,plan) || !validReview(fresh,plan)) end(plan,INVALIDATED,"STALE");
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
          and (not s.running or s.generation<>p.generation)
          and (p.state<>'TRIGGERED' or not jsonb_exists(p.plan,'paper') or ?) and
        """ + LIVE,AiTraderApplication.INSTANCE,paperMode);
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

  record Extremes(SberMarket.Event low, SberMarket.Event high) {
    Extremes add(SberMarket.Event e) {
      return new Extremes(e.price()<low.price()?e:low,e.price()>high.price()?e:high);
    }
  }

  private String protection(Portfolio account, Extremes range, Instant opened, Instant now) {
    var reason = risk.limit(account);
    if (!reason.isEmpty() || range==null) return reason;
    var mark = account.mark();
    var day = now.atZone(MSK).toLocalDate();
    for (var event : account.shorted() ? List.of(range.high(),range.low()) : List.of(range.low(),range.high())) {
      if (!event.at().isAfter(opened)) continue;
      if (event.at().isAfter(now)) throw new IllegalStateException("Ожидание цены");
      account.update(event.price(),day);
      reason = risk.limit(account);
      account.update(mark.doubleValue(),day);
      if (!reason.isEmpty()) return reason;
      reason = risk.limit(account);
      if (!reason.isEmpty()) return reason;
    }
    return "";
  }

  // This path needs only a fresh quote, including during indicator warm-up and AI outages.
  boolean protect(Instant now, Extremes range) {
    if (!portfolios.managedPosition(portfolio())) return false;
    var account = portfolios.load(portfolio());
    if (account.positionPlan()==null) return false;
    var quote = market.current(now);
    if (quote.at().toEpochMilli()<=account.openedMillis() || quote.at().isAfter(now))
      throw new IllegalStateException("Нет новой цены для защиты");
    var plan = opening(account);
    var previous = account.mark();
    var opening = account.opening();
    var peak = account.peak();
    account.update(quote.price(),now.atZone(MSK).toLocalDate());
    String reason = protection(account,range,Instant.ofEpochMilli(account.openedMillis()),now);
    var spec = plan.proposal().spec();
    if (reason.isEmpty()) {
      try {
        if (market.signal(plan.proposal().frame(),spec,now)==spec.closing()) reason="SIGNAL";
      } catch (IllegalStateException warmingUp) {
        // Price limits remain in force without a complete indicator window.
      }
    }
    if (reason.isEmpty()) {
      if (opening.compareTo(account.opening())!=0 || previous.compareTo(account.mark())!=0 || peak.compareTo(account.peak())!=0)
        portfolios.markPaper(portfolio(),account);
      return false;
    }
    var fill = paper.execute(spec.closing(),account.qty().doubleValue(),account.mark());
    if (!portfolios.executePlan(portfolio(),account,plan,quote,fill,reason,null))
      throw new IllegalStateException("Повторить защиту с актуальным портфелем");
    return true;
  }

  void tick(Live live, Instant now) { tick(live,now,null); }

  void tick(Live live, Instant now, Extremes range) {
    var plan = live.plan();
    var p = plan.proposal();
    if (live.state()!=ACTIVE && live.state()!=TRIGGERED) {
      if (!now.isBefore(plan.expires())) end(plan,INVALIDATED,"REVIEW_TIMEOUT");
      return;
    }
    var q = live.state()==TRIGGERED ? market.current(now) : market.view(now).quote();
    if (q.at().isAfter(now)) throw new IllegalStateException("Будущая цена");
    if (live.state()==ACTIVE && market.invalidatedAfter(live.original().captured())) {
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
      boolean closing = p.action()==TradeAction.CLOSE;
      if (!closing && p.hourMsk()!=now.atZone(MSK).getHour()) return;
      var side = closing ? p.spec().closing() : p.spec().opening();
      double qty = closing ? account.qty().doubleValue() : risk.size(account,Market.STOCK,Side.BUY);
      if (qty<=0 || !closing && market.signal(p.frame(),p.spec(),now)!=side) return;
      if (paperMode) {
        portfolios.executePlan(portfolio(),account,plan,q,paper.execute(side,qty,price),null,() -> {
          if (!allowed(live.original(),plan)) return false;
          var check=Instant.now();
          var view=market.view(check);
          return q.equals(view.quote()) && !market.invalidatedAfter(live.original().captured())
              && (closing || (p.hourMsk()==check.atZone(MSK).getHour()
                  && market.signal(p.frame(),p.spec(),check)==side));
        });
        return;
      }
      memory.db().update("""
          update shadow_plans set state='TRIGGERED',history=array_append(history,'TRIGGERED'),
            entered=?,entry=?,quantity=? where id=? and version=? and state='ACTIVE'
            and plan=?::jsonb and review->>'verdict'='APPROVE'
          """ + OWNER,Timestamp.from(q.at()),price,qty,plan.id(),plan.version(),memory.json(plan),AiTraderApplication.INSTANCE);
      return;
    }
    if (p.action()!=TradeAction.CLOSE && !q.at().isAfter(live.entered())) return;
    var account = memory.read(memory.json(live.original().portfolio()),Portfolio.class);
    boolean close = p.action()==TradeAction.CLOSE;
    if (!close) {
      account.update(live.entry().doubleValue(),live.entered().atZone(MSK).toLocalDate());
      account.apply(p.action(),paper.execute(p.spec().opening(),live.quantity(),live.entry()));
    }
    account.update(q.price(),now.atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
    String reason = protection(account,range,live.entered(),now);
    if (close) reason = "CLOSE";
    else if (reason.isEmpty() && expired) reason = "TTL";
    else if (reason.isEmpty() && market.signal(p.frame(),p.spec(),now)==p.spec().closing()) reason = "SIGNAL";
    if (reason.isEmpty()) return;
    var exit = close ? live.entry() : price;
    var sell = paper.execute(p.spec().closing(),live.quantity(),exit);
    var before = account.realized();
    account.apply(TradeAction.CLOSE,sell);
    var net = account.realized().subtract(before);
    memory.db().update("""
        update shadow_plans set state='EXECUTED',history=array_append(history,'EXECUTED'),
          finished=?,exit_price=?,net=?,reason=? where id=? and version=? and state='TRIGGERED' and plan=?::jsonb
        """ + " and exists(select from settings where owner_id=? and running)",Timestamp.from(q.at()),exit,net,reason,plan.id(),plan.version(),memory.json(plan),AiTraderApplication.INSTANCE);
  }
}
