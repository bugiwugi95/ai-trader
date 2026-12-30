package trader.research.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.client.JsonWriter;
import trader.config.TradingProperties;
import trader.research.service.Backtester.*;
import trader.research.service.ResearchTools;
import trader.research.service.ResearchTools.*;
import trader.research.strategy.StrategyRegistry;

@Repository
public class ResearchRepository {
  private final JdbcTemplate db;
  private final ObjectMapper mapper;
  private final TradingProperties settings;

  public ResearchRepository(JdbcTemplate db, ObjectMapper mapper, TradingProperties settings) {
    this.db = db;
    this.mapper = mapper;
    this.settings = settings;
  }

  private String json(Object value) {
    return JsonWriter.write(mapper, value);
  }

  @EventListener(ApplicationReadyEvent.class)
  @Transactional
  public void register() {
    for (var d : StrategyRegistry.VERSIONS) {
      db.update(
          """
          insert into strategy_versions(strategy_id,version,definition,admission)
          values(?,?,?::jsonb,?) on conflict do nothing
          """,
          d.id().name(),
          d.version(),
          json(d),
          d.status().name());
    }
  }

  public void checkResearch(List<StrategyRegistry.Spec> specs) {
    for (var spec : specs) {
      if (!available(spec))
        throw new IllegalStateException("Версия заблокирована или определение изменилось");
    }
  }

  public boolean available(StrategyRegistry.Spec spec) {
    var d = StrategyRegistry.definition(spec.id(), spec.version());
    return db.queryForObject(
          """
          select exists(select 1 from strategy_versions where strategy_id=? and version=?
            and admission <> 'BLOCKED' and definition @> ?::jsonb and definition <@ ?::jsonb)
          """,
          Boolean.class,
          spec.id().name(),
          spec.version(),
          json(d),
          json(d));
  }

  private static String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public String storeDataset(Dataset data) {
    var key = digest(json(data));
    db.update(
        """
        insert into research_datasets values(?,'SBER',?,?,?::jsonb) on conflict do nothing
        """,
        key,
        data.frame().name(),
        data.source(),
        json(data.bars()));
    return key;
  }

  // Only a completed Pro walk-forward can validate its own held-out results.
  // Never promote an entire strategy version or rewrite earlier review decisions.
  private boolean validated(Experiment experiment, List<Result> results, String dataset) {
    if (experiment.snapshot() == null || experiment.step() != 4
        || !"TINVEST:SBER".equals(experiment.data().source())) return false;
    int size = experiment.data().bars().size();
    if (size < 160) return false;
    var forward = results.stream().filter(r -> r.range().phase() != Phase.IN_SAMPLE).toList();
    if (forward.size() != 2
        || !forward.getFirst().range().equals(new Range(size * 3 / 5, size * 4 / 5, Phase.VALIDATION))
        || !forward.getLast().range().equals(new Range(size * 4 / 5, size, Phase.OUT_OF_SAMPLE))
        || !forward.getFirst().spec().equals(forward.getLast().spec())) return false;
    for (var result : forward) {
      var metrics = result.metrics();
      if (metrics.trades() <= 0 || metrics.profit().signum() <= 0
          || metrics.drawdownPct().doubleValue() >= settings.drawdown() * 100) return false;
    }
    return db.queryForObject(
        """
        select exists(select from agent_memory a join settings s using(generation)
          where s.id=1 and s.running and s.shadow_enabled and s.multi_paper and not s.halted
            and a.snapshot=? and a.role='RESEARCHER' and a.model=? and a.dataset=?
            and a.trust='HYPOTHESIS' and a.expires>clock_timestamp() and a.result=?::jsonb
            and (select count(*) from agent_experiments x where x.snapshot=a.snapshot
                 and x.step between 1 and 3)=3)
        """,
        Boolean.class, experiment.snapshot(), TradingProperties.Model.PRO.id,
        dataset, experiment.hypothesis());
  }

  @Transactional
  public UUID save(Experiment experiment, List<Result> results) {
    var key = storeDataset(experiment.data());
    boolean validated = validated(experiment, results, key);
    UUID id = UUID.randomUUID();
    db.update(
        "insert into research_hypotheses(id,hypothesis,review_status) values(?,?,?)",
        id, experiment.hypothesis(), validated ? "VALIDATED" : "UNREVIEWED");
    for (var result : results) {
      var spec = result.spec();
      var parameters =
          Map.of(
              "spec",
              spec,
              "capital",
              experiment.capital(),
              "range",
              result.range(),
              "engine",
              2,
              "settings",
              settings);
      if (db.update(
              """
          insert into backtest_results(hypothesis_id,dataset,strategy_id,version,parameters,metrics,windows,trades,review_status)
          select ?,?,strategy_id,version,?::jsonb,?::jsonb,?::jsonb,?::jsonb,? from strategy_versions
          where strategy_id=? and version=? and admission <> 'BLOCKED'
          """,
              id,
              key,
              json(parameters),
              json(ResearchTools.analyzeTradePerformance(result)),
              json(ResearchTools.analyzeTradingWindows(result)),
              json(result.trades()),
              validated && result.range().phase() != Phase.IN_SAMPLE ? "VALIDATED" : "UNREVIEWED",
              spec.id().name(),
              spec.version())
          != 1) throw new IllegalStateException("Нет разрешения на исследование");
    }
    if (experiment.snapshot() != null)
      db.update(
          "insert into agent_experiments(snapshot,hypothesis,step) values(?,?,?)",
          experiment.snapshot(),
          id,
          experiment.step());
    return id;
  }
}
