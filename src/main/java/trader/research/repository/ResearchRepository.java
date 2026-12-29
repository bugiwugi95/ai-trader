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
      var d = StrategyRegistry.definition(spec.id(), spec.version());
      if (!db.queryForObject(
          """
          select exists(select 1 from strategy_versions where strategy_id=? and version=?
            and admission <> 'BLOCKED' and definition @> ?::jsonb and definition <@ ?::jsonb)
          """,
          Boolean.class,
          spec.id().name(),
          spec.version(),
          json(d),
          json(d)))
        throw new IllegalStateException("Версия заблокирована или определение изменилось");
    }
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

  @Transactional
  public UUID save(Experiment experiment, List<Result> results) {
    var key = storeDataset(experiment.data());
    UUID id = UUID.randomUUID();
    db.update(
        "insert into research_hypotheses(id,hypothesis) values(?,?)", id, experiment.hypothesis());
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
          insert into backtest_results(hypothesis_id,dataset,strategy_id,version,parameters,metrics,windows,trades)
          select ?,?,strategy_id,version,?::jsonb,?::jsonb,?::jsonb,?::jsonb from strategy_versions
          where strategy_id=? and version=? and admission <> 'BLOCKED'
          """,
              id,
              key,
              json(parameters),
              json(ResearchTools.analyzeTradePerformance(result)),
              json(ResearchTools.analyzeTradingWindows(result)),
              json(result.trades()),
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
