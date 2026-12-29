package trader.shadow;

import com.fasterxml.jackson.databind.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import trader.AiTraderApplication;
import trader.client.JsonWriter;
import trader.config.TradingProperties.*;
import trader.market.SberMarket.*;
import trader.portfolio.Portfolio;
import trader.research.StrategyRegistry.*;

@Component
public record AgentMemory(JdbcTemplate db, ObjectMapper mapper) {
  record Snapshot(UUID id, Instant captured, long generation, String event, View market, Portfolio portfolio) {}
  record Evidence(long result, Spec spec, Frame frame, java.math.BigDecimal profit, int trades,
      java.math.BigDecimal drawdown) {}

  String json(Object value) { return JsonWriter.write(mapper, value); }

  <T> T read(String json, Class<T> type) {
    try {
      return mapper.readValue(json, type);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Некорректная запись памяти");
    }
  }

  long generation() {
    return db.queryForObject("select generation from settings where id=1 and running and owner_id=?",
        Long.class, AiTraderApplication.INSTANCE);
  }

  void begin(Snapshot s, AgentRole role, Model model, Object skills, Instant until) {
    db.update("""
        insert into agent_memory(snapshot,role,model,prompt_version,skills,facts,generation,expires)
        values(?,?,?,1,?::jsonb,?::jsonb,?,?)
        """, s.id(), role.name(), model.id, json(skills), json(s), s.generation(), Timestamp.from(until));
  }

  void finish(Snapshot s, AgentRole role, Object value, String error) {
    String trust = error != null ? "REJECTED" : role == AgentRole.RESEARCHER ? "HYPOTHESIS" : "INTERPRETATION";
    if (db.update("""
        update agent_memory set trust=?,result=?::jsonb,reason=?,available=clock_timestamp()
        where snapshot=? and role=? and trust='PENDING'
        """, trust, json(value), error, s.id(), role.name()) != 1) throw new IllegalStateException();
  }

  Optional<Agents.Observation> observation() {
    return db.query("""
        select result from (
          select result,trust,expires from agent_memory where role='OBSERVER'
            and available<=statement_timestamp() and generation=(select generation from settings where id=1)
          order by started desc limit 1
        ) recent where trust='INTERPRETATION' and expires>statement_timestamp()
        """, (rs,i) -> read(rs.getString(1), Agents.Observation.class)).stream().findFirst();
  }

  List<Evidence> evidence() {
    return db.query("""
        select b.id,b.parameters->'spec',d.timeframe,b.metrics->>'profit',b.metrics->>'trades',
          b.metrics->>'drawdownPct'
        from backtest_results b join research_hypotheses h on h.id=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        join strategy_versions v using(strategy_id,version)
        join agent_experiments x on x.hypothesis=h.id
        join agent_memory a on a.snapshot=x.snapshot and a.role=x.role
        where a.trust='HYPOTHESIS' and a.available<=statement_timestamp() and a.expires>statement_timestamp()
          and b.review_status='VALIDATED' and h.review_status='VALIDATED'
          and b.parameters#>>'{range,phase}'='OUT_OF_SAMPLE'
          and d.source='TINVEST:SBER' and d.symbol='SBER' and v.admission<>'BLOCKED'
        order by b.id desc limit 6
        """, (rs,i) -> new Evidence(rs.getLong(1), read(rs.getString(2), Spec.class),
            Frame.valueOf(rs.getString(3)), rs.getBigDecimal(4), rs.getInt(5), rs.getBigDecimal(6)));
  }

  List<Map<String,Object>> previousTests() {
    return db.queryForList("""
        select b.strategy_id, b.parameters#>>'{spec,value}' as parameter, b.review_status,
          b.metrics->>'profit' as profit,b.metrics->>'trades' as trades,
          b.metrics->>'drawdownPct' as drawdown, left(b.windows::text,400) as windows_msk,
          b.parameters#>>'{range,phase}' as phase, d.source
        from backtest_results b join agent_experiments x on x.hypothesis=b.hypothesis_id
        join research_datasets d on d.digest=b.dataset
        join agent_memory a on a.snapshot=x.snapshot and a.role=x.role
        where a.trust='HYPOTHESIS' and a.expires>statement_timestamp()
          and a.available<=statement_timestamp()
        order by b.id desc limit 3
        """);
  }

  List<Map<String,Object>> performance() {
    return db.queryForList("""
        select plan#>>'{proposal,spec,id}' as strategy, state, reason, round(net,2) as net,
          extract(hour from entered at time zone 'Europe/Moscow') as hour_msk
        from shadow_plans where finished between statement_timestamp()-interval '30 days'
          and statement_timestamp() order by version desc limit 6
        """);
  }

  public String status() {
    var lines = db.query("""
        select role,trust,reason,result->>'regime',result->>'opportunity',
          result#>>'{spec,id}',result->>'verdict',expires<=statement_timestamp()
        from (values ('OBSERVER'),('RESEARCHER'),('TRADER'),('REVIEWER')) as r(wanted)
        cross join lateral (select * from agent_memory where role=r.wanted order by started desc limit 1) a
        """, (rs,i) -> switch (AgentRole.valueOf(rs.getString(1))) {
          case OBSERVER -> "Lite · " + Objects.toString(rs.getString(4), "—") + " " + Objects.toString(rs.getString(5),"");
          case RESEARCHER -> "Pro · " + Objects.toString(rs.getString(6),"—");
          case TRADER -> "Ultra · " + Objects.toString(rs.getString(6),"—");
          case REVIEWER -> "Max · " + Objects.toString(rs.getString(7),"—");
        } + " " + Objects.toString(rs.getString(3),rs.getString(2)) + (rs.getBoolean(8) ? " (истекло)" : ""));
    lines.addAll(db.queryForList("""
        select concat('План v',version,' · ',plan#>>'{proposal,action}',' ',plan#>>'{proposal,frame}',
          ' ',state,' ',reason,' ',round(net,2)) from shadow_plans order by version desc limit 1
        """, String.class));
    return lines.isEmpty() ? "Нет наблюдений или свежих данных" : String.join("\n",lines)
        .replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
  }
}
