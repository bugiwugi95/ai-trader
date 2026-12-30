package trader.shadow.repository;

import com.fasterxml.jackson.databind.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import trader.AiTraderApplication;
import trader.client.JsonWriter;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.market.client.SberMarket.*;
import trader.portfolio.model.Portfolio;
import trader.research.service.Backtester;
import trader.research.strategy.StrategyRegistry.*;
import trader.shadow.dto.AgentResponse.*;

@Component
public record AgentMemory(JdbcTemplate db, ObjectMapper mapper) {
  public record Snapshot(
      UUID id, Instant captured, long generation, String event, View market, Portfolio portfolio) {}

  public record Evidence(
      long result,
      Spec spec,
      Frame frame,
      java.math.BigDecimal profit,
      int trades,
      java.math.BigDecimal drawdown,
      String dataset,
      List<Integer> hours,
      Instant first,
      Instant last) {
    public boolean confirms(Evidence other) {
      return spec.equals(other.spec) && frame == other.frame && !dataset.equals(other.dataset)
          && (!last.plusSeconds(frame.seconds()).isAfter(other.first)
              || !other.last.plusSeconds(frame.seconds()).isAfter(first));
    }
  }

  public String json(Object value) {
    return JsonWriter.write(mapper, value);
  }

  public <T> T read(String json, Class<T> type) {
    try {
      return mapper.readValue(json, type);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Некорректная запись памяти");
    }
  }

  public long generation() {
    return db.queryForObject(
        "select generation from settings where id=1 and running and shadow_enabled and owner_id=?",
        Long.class,
        AiTraderApplication.INSTANCE);
  }

  public void begin(Snapshot s, AgentRole role, Model model, Object skills, Instant until) {
    db.update(
        """
        insert into agent_memory(snapshot,role,model,prompt_version,skills,facts,generation,expires)
        values(?,?,?,?,?::jsonb,?::jsonb,?,?)
        """,
        s.id(),
        role.name(),
        model.id,
        role == AgentRole.RESEARCHER ? ("EXPERIENCE".equals(s.event()) ? 4 : 3)
            : role == AgentRole.TRADER ? 8 : 5,
        json(skills),
        json(s),
        s.generation(),
        Timestamp.from(until));
  }

  public void finish(Snapshot s, AgentRole role, Object value, String error) {
    String trust =
        error != null ? "REJECTED"
            : role == AgentRole.RESEARCHER && !(value instanceof Experience)
                ? "HYPOTHESIS" : "INTERPRETATION";
    if (db.update(
            """
        with owner as (select id from settings where id=1 for share)
        update agent_memory set trust=?,result=?::jsonb,reason=?,available=clock_timestamp()
        from owner where snapshot=? and role=? and trust='PENDING'
        """,
            trust,
            json(value),
            error,
            s.id(),
            role.name())
        != 1) throw new IllegalStateException();
  }

  public Optional<Observation> observation() {
    return latest(AgentRole.OBSERVER, Observation.class);
  }

  public <T> Optional<T> latest(AgentRole role, Class<T> type) {
    return db
        .query(
            """
        select result from (
          select result,trust,expires from agent_memory where role=?
            and available<=statement_timestamp() and generation=(select generation from settings where id=1)
          order by started desc limit 1
        ) recent where trust='INTERPRETATION' and expires>statement_timestamp()
        """,
            (rs, i) -> read(rs.getString(1), type), role.name())
        .stream()
        .findFirst();
  }

  public List<Evidence> evidence() {
    return evidence(null, null);
  }

  public List<Evidence> evidence(Long first, Long second) {
    return db.query(
        """
        select b.id,b.parameters->'spec',d.timeframe,b.metrics->>'profit',b.metrics->>'trades',
          b.metrics->>'drawdownPct',b.dataset,
          array(select key::int from jsonb_each(b.windows) where (value->>'profit')::numeric>0),
          d.bars->0->>'start',d.bars->-1->>'start'
        from backtest_results b join research_hypotheses h on h.id=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        join strategy_versions v using(strategy_id,version)
        join agent_experiments x on x.hypothesis=h.id
        join agent_memory a on a.snapshot=x.snapshot and a.role=x.role
        where (?::bigint is null or b.id in (?,?)) and x.step=4 and a.dataset=b.dataset and a.prompt_version=3 and b.parameters->>'engine'='2'
          and not exists(select from settings s cross join unnest(array['rsi','fast','slow','signal','lower','upper',
              'position','dailyLoss','drawdown','stopLoss','takeProfit','fee','slippage']) as k
            where s.id=1 and b.parameters->'settings'->k is distinct from s.config->k)
          and a.trust='HYPOTHESIS' and a.available<=statement_timestamp() and a.expires>statement_timestamp()
          and b.review_status='VALIDATED' and h.review_status='VALIDATED'
          and b.parameters#>>'{range,phase}'='OUT_OF_SAMPLE'
          and d.source='TINVEST:SBER' and d.symbol='SBER' and v.admission<>'BLOCKED'
        order by b.id desc
        """,
        (rs, i) ->
            new Evidence(
                rs.getLong(1),
                read(rs.getString(2), Spec.class),
                Frame.valueOf(rs.getString(3)),
                rs.getBigDecimal(4),
                rs.getInt(5),
                rs.getBigDecimal(6),
                rs.getString(7),
                List.of((Integer[]) rs.getArray(8).getArray()),
                Instant.parse(rs.getString(9)),
                Instant.parse(rs.getString(10))),
        first,
        first,
        second);
  }

  public List<Map<String, Object>> previousTests() {
    return previousTests(Instant.now());
  }

  public List<Map<String, Object>> previousTests(Instant before) {
    return db.queryForList(
        """
        select b.strategy_id, b.parameters#>>'{spec,value}' as parameter, b.review_status,
          b.metrics->>'profit' as profit,b.metrics->>'trades' as trades,
          b.metrics->>'drawdownPct' as drawdown, left(b.windows::text,400) as windows_msk,
          b.parameters#>>'{range,phase}' as phase, d.source
        from backtest_results b join agent_experiments x on x.hypothesis=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        join agent_memory a on a.snapshot=x.snapshot and a.role=x.role
        where a.trust='HYPOTHESIS' and a.expires>statement_timestamp()
          and a.available<=statement_timestamp() and a.available<?
          and (d.bars->-1->>'start')::timestamptz<?
        order by b.id desc limit 3
        """,
        Timestamp.from(before),
        Timestamp.from(before));
  }

  public List<Map<String, Object>> costRejections(Instant before, boolean paper) {
    return db.queryForList("""
        select version, state, reason from shadow_plans
        where state in ('REJECTED','INVALIDATED') and starts_with(reason,'NON_POSITIVE_NET ')
          and plan->>'paper'=? and finished<=?
        order by version desc limit 3
        """, Boolean.toString(paper), Timestamp.from(before));
  }

  public List<Map<String, Object>> performance(Instant before) {
    return db.queryForList(
        """
        select strategy,state,reason,net,extract(hour from at_time at time zone 'Europe/Moscow') as hour_msk
        from (
          select coalesce(plan#>>'{proposal,spec,id}', case when a.prompt_version>=5 then 'MAX' else 'ULTRA' end) as strategy,state,p.reason,round(net,2) as net,finished as at_time
            from shadow_plans p join agent_memory a on a.snapshot=p.snapshot and a.role='TRADER'
            where finished is not null and p.reason is distinct from 'PAPER'
          union all
          select strategy_version,'PAPER',exit_reason,round(realized,2),at_time from orders where realized is not null
        ) recent where at_time between statement_timestamp()-interval '30 days'
          and least(statement_timestamp(),?) order by at_time desc limit 6
        """,
        Timestamp.from(before));
  }

  public record Lessons(String losses, String successes, String mistakes, List<String> advice) {
    public Lessons {
      if (advice.size() > 4) throw new IllegalArgumentException();
      var lines = new ArrayList<>(List.of(losses, successes, mistakes));
      lines.addAll(advice);
      for (String line : lines)
        if (line.length() > 140 || !line.matches(".*[А-Яа-яЁё].*")
            || line.codePoints().anyMatch(Character::isISOControl))
          throw new IllegalArgumentException();
      var distinct = new LinkedHashMap<String, String>();
      for (String item : advice) {
        String key = item.toLowerCase(Locale.ROOT).replaceAll("[^а-яёa-z0-9]", "");
        distinct.putIfAbsent(key, item.strip());
      }
      advice = List.copyOf(distinct.values());
    }
  }

  public record Experience(long revision, long trades, long wins, long losses,
                           java.math.BigDecimal net, String firstEntryDay, String lastEntryDay,
                           Lessons lessons) {}

  // Claim complete pairs in one statement. A crashed worker leaves a short lease.
  public List<Map<String, Object>> claimTrades(Snapshot s, String portfolio) {
    return db.queryForList("""
        with batch as (
          select c.id, o.action as direction, o.at_time at time zone 'Europe/Moscow' as entry_msk,
            round(extract(epoch from c.at_time-o.at_time)) as seconds,
            t.quantity, t.price as entry, u.price as exit_price, t.commission+u.commission as fees,
            (abs(t.price-o.execution_quote)+abs(u.price-c.execution_quote))*t.quantity as slippage,
            c.realized as net, c.exit_reason, p.plan->'decision' as idea,
            q.plan#>>'{decision,reason}' as exit_idea
          from orders c join orders o on o.plan_id=c.position_plan and o.portfolio=c.portfolio
          join trades t on t.order_id=o.id join trades u on u.order_id=c.id
          join shadow_plans p on p.id=o.plan_id and p.snapshot=o.snapshot_id
          left join shadow_plans q on q.id=c.plan_id and q.snapshot=c.snapshot_id
          left join agent_memory a on a.snapshot=c.experience_snapshot and a.role='RESEARCHER'
          where c.portfolio=? and o.strategy_version='MAX' and c.strategy_version='MAX'
            and o.action in ('OPEN_LONG','OPEN_SHORT') and c.action='CLOSE'
            and c.status='FILLED' and o.status='FILLED' and c.realized is not null
            and o.at_time<=c.at_time and c.at_time<? and c.at_time>statement_timestamp()-interval '30 days'
            and (c.experience_snapshot is null or (c.experience_started<now()-interval '30 minutes'
                 and a.trust is distinct from 'INTERPRETATION'))
          order by c.at_time,c.id limit 16 for update of c skip locked
        ), claimed as (
          update orders c set experience_snapshot=?,experience_started=clock_timestamp()
          from batch b where c.id=b.id and (select count(*) from batch)>=10 returning c.id
        )
        select direction,entry_msk::text,seconds,quantity,entry,exit_price,fees,slippage,net,exit_reason,
          idea->>'frame' as frame,idea->>'stop' as stop,idea->>'target' as target,
          left(idea->>'reason',180) as rationale,left(exit_idea,180) as exit_idea
        from batch join claimed using(id) order by entry_msk
        """, portfolio, Timestamp.from(s.captured()), s.id());
  }

  public List<Experience> experience(Instant before) {
    return db.query("""
        select result from agent_memory where role='RESEARCHER' and prompt_version=4
          and trust='INTERPRETATION' and available<?
        order by (result->>'revision')::bigint desc limit 1
        """, (rs, i) -> read(rs.getString(1), Experience.class), Timestamp.from(before));
  }

  public void compact() {
    db.update(
        """
        with old as (select snapshot,role from agent_memory a
          where expires < now()-interval '30 days' and role in ('OBSERVER','ANALYST')
          order by expires limit 500 for update skip locked),
        removed as (delete from agent_memory a using old o where a.snapshot=o.snapshot and a.role=o.role
          returning (started at time zone 'Europe/Moscow')::date as day,a.role,trust)
        insert into agent_daily select day,role,trust,count(*) from removed group by day,role,trust
        on conflict(day,role,trust) do update set count=agent_daily.count+excluded.count
        """);
    db.update(
        """
        update agent_memory set facts='{}' where (snapshot,role) in (
          select snapshot,role from agent_memory a where expires<now()-interval '30 days'
            and facts<>'{}' and role<>'OBSERVER'
            and not exists(select from shadow_plans p where p.snapshot=a.snapshot)
          order by expires limit 200)
        """);
  }

  public boolean hasWindow(int hour) {
    var rows = evidence().stream()
        .filter(e -> e.hours().contains(hour) && e.profit().signum() > 0 && e.trades() > 0)
        .toList();
    return rows.stream().anyMatch(a -> rows.stream().anyMatch(a::confirms));
  }

  public record LastResult(AgentRole role, Instant at, boolean current, String trust,
                           String reason, JsonNode result, Instant planExpiry, Instant success) {}

  public List<LastResult> latestRoles() {
    return db.query(
        """
        select a.role, coalesce(a.available,a.started),
          s.running and s.shadow_enabled and a.generation=s.generation and a.expires>statement_timestamp(),
          a.trust,a.reason,a.result,p.plan->'expires',
          (select prev.available from agent_memory prev where prev.role=a.role
            and prev.trust in ('INTERPRETATION','HYPOTHESIS') and prev.available is not null
            order by prev.started desc limit 1)
        from settings s cross join (values ('OBSERVER'),('TRADER'),('ANALYST'),('RESEARCHER')) r(wanted)
        cross join lateral (select * from agent_memory where role=r.wanted and (role<>'TRADER' or prompt_version>=5) order by started desc limit 1) a
        left join shadow_plans p on p.snapshot=a.snapshot and a.role='TRADER'
        where s.id=1
        """,
        (rs, i) -> new LastResult(AgentRole.valueOf(rs.getString(1)), rs.getTimestamp(2).toInstant(),
            rs.getBoolean(3), rs.getString(4), rs.getString(5),
            read(Objects.toString(rs.getString(6), "{}"), JsonNode.class),
            rs.getString(7) == null ? null : read(rs.getString(7), Instant.class),
            rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant()));
  }

  public String status() {
    var lines =
        db.query(
            """
        select role,trust,reason,result->>'regime',result->>'opportunity',
          result#>>'{spec,id}',result->>'action',expires<=statement_timestamp()
        from (values ('OBSERVER'),('RESEARCHER'),('TRADER'),('ANALYST')) as r(wanted)
        cross join lateral (select * from agent_memory where role=r.wanted and (role<>'TRADER' or prompt_version>=5) order by started desc limit 1) a
        """,
            (rs, i) ->
                switch (AgentRole.valueOf(rs.getString(1))) {
                      case OBSERVER ->
                          "Lite · "
                              + Objects.toString(rs.getString(4), "—")
                              + " "
                              + Objects.toString(rs.getString(5), "");
                      case RESEARCHER -> "Pro · " + Objects.toString(rs.getString(6), "—");
                      case ANALYST -> "Ultra · " + Objects.toString(rs.getString(5), "—");
                      case REVIEWER -> "Архив";
                      case TRADER -> "Max · " + Objects.toString(rs.getString(7), "—");
                    }
                    + " "
                    + Objects.toString(rs.getString(3), rs.getString(2))
                    + (rs.getBoolean(8) ? " (истекло)" : ""));
    lines.addAll(
        db.queryForList(
            """
        select concat('План v',version,' · ',plan#>>'{proposal,action}',' ',plan#>>'{proposal,frame}',
          ' ',plan#>>'{proposal,hourMsk}', 'ч МСК ',state,' ',reason,' ',round(net,2)) from shadow_plans order by version desc limit 1
        """,
            String.class));
    return lines.isEmpty()
        ? "Нет наблюдений или свежих данных"
        : String.join("\n", lines).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  public record Pending(UUID id, Hypothesis hypothesis, Backtester.Dataset data, int completed) {}

  public List<Pending> pendingResearch() {
    return db.query(
        """
        select a.snapshot,a.result,d.source,d.timeframe,d.bars,
            (select count(*) from agent_experiments x where x.snapshot=a.snapshot) as completed
        from agent_memory a join research_datasets d on d.digest=a.dataset
        where a.role='RESEARCHER' and a.prompt_version=3 and a.trust='HYPOTHESIS' and a.expires>now()
          and not exists(select from agent_experiments x where x.snapshot=a.snapshot and x.step=4)
        order by a.started limit 1
        """,
        (rs, i) ->
            new Pending(
                rs.getObject(1, UUID.class),
                read(rs.getString(2), Hypothesis.class),
                new Backtester.Dataset(
                    rs.getString(3),
                    SberMarket.Frame.valueOf(rs.getString(4)),
                    List.of(read(rs.getString(5), Backtester.Candle[].class))),
                rs.getInt(6)));
  }

  public void rejectExperiment(UUID id) {
    db.update("update agent_memory set trust='REJECTED',reason='EXPERIMENT' where snapshot=?", id);
  }

  public void linkDataset(String dataset, UUID snapshot) {
    db.update(
        "update agent_memory set dataset=? where snapshot=? and role='RESEARCHER' and trust='PENDING'",
        dataset,
        snapshot);
  }
}
