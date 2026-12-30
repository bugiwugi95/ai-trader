package trader.shadow.repository;

import static trader.shadow.model.TradingPlan.State.*;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.AiTraderApplication;
import trader.shadow.model.TradingPlan;
import trader.shadow.model.TradingPlan.*;
import trader.shadow.repository.AgentMemory.*;

@Component
public record ShadowPlanRepository(AgentMemory memory) {
  private static final String LIVE = "state in ('DRAFT','REVIEW','APPROVED','ACTIVE','TRIGGERED')";
  private static final String OWNER =
      """
       and exists(select from settings s where s.running and s.shadow_enabled and s.owner_id=? and s.generation=shadow_plans.generation)
      """;

  public record Live(
      TradingPlan plan,
      State state,
      Instant activated,
      Instant entered,
      BigDecimal entry,
      double quantity,
      Snapshot original) {}

  public TradingPlan opening(UUID positionPlan) {
    return memory
        .db()
        .queryForObject(
            "select plan from shadow_plans where id=? and state='EXECUTED'",
            (rs, i) -> memory.read(rs.getString(1), TradingPlan.class),
            positionPlan);
  }

  public boolean advance(TradingPlan p, State from, State to, Review review) {
    return memory
            .db()
            .update(
                """
        update shadow_plans set state=?,history=array_append(history,?::text),
          review=coalesce(?::jsonb,review),reason=?,activated=case when ?='ACTIVE' then clock_timestamp() end,
          finished=case when ?='REJECTED' then clock_timestamp() end
        where id=? and version=? and state=? and plan=?::jsonb
        """
                    + OWNER,
                to.name(),
                to.name(),
                review == null ? null : memory.json(review),
                to == REJECTED ? review.reason().name() : null,
                to.name(),
                to.name(),
                p.id(),
                p.version(),
                from.name(),
                memory.json(p),
                AiTraderApplication.INSTANCE)
        == 1;
  }

  public void end(TradingPlan p, State state, String reason) {
    int changed = memory
        .db()
        .update(
            """
        update shadow_plans set state=?,history=array_append(history,?::text),reason=?,finished=clock_timestamp()
        where id=? and version=? and
        """
                + LIVE
                + OWNER,
            state.name(),
            state.name(),
            reason,
            p.id(),
            p.version(),
            AiTraderApplication.INSTANCE);
    if (changed == 1) org.slf4j.LoggerFactory.getLogger(ShadowPlanRepository.class).info(
        "event=plan_ended snapshot={} plan={} state={} reason={}", p.snapshot(), p.id(), state, reason);
  }

  public void recover(boolean paperMode) {
    memory
        .db()
        .update(
            """
        update shadow_plans p set state='INVALIDATED',history=array_append(history,'INVALIDATED'),
          reason='RESTART_OR_STOP',finished=clock_timestamp() from settings s where s.owner_id=?
          and (not s.running or not s.shadow_enabled or s.generation<>p.generation)
          and (p.state<>'TRIGGERED' or not jsonb_exists(p.plan,'paper') or ?) and
        """
                + LIVE,
            AiTraderApplication.INSTANCE,
            paperMode);
    memory
        .db()
        .update(
            """
        update agent_memory a set trust='REJECTED',reason='INTERRUPTED',available=clock_timestamp()
        from settings s where s.owner_id=? and trust='PENDING' and (not s.running or not s.shadow_enabled or s.generation<>a.generation)
        """,
            AiTraderApplication.INSTANCE);
  }

  public record Summary(TradingPlan plan, State state, String reason, boolean current) {}

  public Optional<Summary> latest() {
    return memory.db().query(
        """
        select p.plan,p.state,p.reason,s.running and s.shadow_enabled and p.generation=s.generation
        from shadow_plans p cross join settings s where s.id=1
        order by p.version desc limit 1
        """,
        (rs, i) -> new Summary(memory.read(rs.getString(1), TradingPlan.class),
            State.valueOf(rs.getString(2)), rs.getString(3), rs.getBoolean(4)))
        .stream().findFirst();
  }

  public Optional<Live> live() {
    return memory
        .db()
        .query(
            """
        select plan,state,activated,entered,entry,quantity,facts from shadow_plans
        join agent_memory using(snapshot) where role='TRADER' and
        """
                + LIVE,
            (rs, i) ->
                new Live(
                    memory.read(rs.getString(1), TradingPlan.class),
                    State.valueOf(rs.getString(2)),
                    rs.getObject(3, OffsetDateTime.class) == null
                        ? null
                        : rs.getTimestamp(3).toInstant(),
                    rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant(),
                    rs.getBigDecimal(5),
                    rs.getDouble(6),
                    memory.read(rs.getString(7), Snapshot.class)))
        .stream()
        .findFirst();
  }

  public long nextVersion() {
    return memory.db().queryForObject("select nextval('shadow_version')", Long.class);
  }

  public boolean draft(TradingPlan plan, Snapshot s) {
    return memory
            .db()
            .update(
                """
        insert into shadow_plans(id,version,snapshot,generation,plan,state)
        select ?,?,?,?,?::jsonb,'DRAFT' from settings where owner_id=? and running and shadow_enabled and generation=?
        on conflict do nothing
        """,
                plan.id(),
                plan.version(),
                s.id(),
                s.generation(),
                memory.json(plan),
                AiTraderApplication.INSTANCE,
                s.generation())
        == 1;
  }

  public void trigger(TradingPlan plan, Instant at, BigDecimal price, double qty) {
    memory
        .db()
        .update(
            """
          update shadow_plans set state='TRIGGERED',history=array_append(history,'TRIGGERED'),
            entered=?,entry=?,quantity=? where id=? and version=? and state='ACTIVE'
            and plan=?::jsonb and review->>'verdict'='APPROVE'
          """
                + OWNER,
            Timestamp.from(at),
            price,
            qty,
            plan.id(),
            plan.version(),
            memory.json(plan),
            AiTraderApplication.INSTANCE);
  }

  public void execute(
      TradingPlan plan, Instant at, BigDecimal exit, BigDecimal net, String reason) {
    memory
        .db()
        .update(
            """
        update shadow_plans set state='EXECUTED',history=array_append(history,'EXECUTED'),
          finished=?,exit_price=?,net=?,reason=? where id=? and version=? and state='TRIGGERED' and plan=?::jsonb
        """
                + " and exists(select from settings where owner_id=? and running and shadow_enabled)",
            Timestamp.from(at),
            exit,
            net,
            reason,
            plan.id(),
            plan.version(),
            memory.json(plan),
            AiTraderApplication.INSTANCE);
  }
}
