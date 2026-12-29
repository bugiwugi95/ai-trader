package trader.research.service;

import static org.junit.jupiter.api.Assertions.*;
import static trader.research.service.BacktesterTest.*;
import static trader.research.strategy.StrategyRegistry.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import trader.research.service.ResearchTools.Experiment;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class ResearchDatabaseTest {
  @MockitoBean TradingScheduler backgroundScheduler;
  @Autowired ResearchTools tools;
  @Autowired JdbcTemplate db;

  @Test
  void negativeResultAndInputsPersistWithoutPromotion() {
    var experiment =
        new Experiment("Пробой после роста", fixture(bar(35, 302, 340, 250, 330)), 100000);
    var report = tools.runBacktest(experiment, BREAK);
    assertTrue(
        db.queryForObject(
            """
        select (metrics->>'profit')::numeric < 0 and jsonb_array_length(bars)=36
          and (parameters->'spec'->>'value')::int=10 and jsonb_exists(windows,'10')
          and r.review_status='UNREVIEWED' and h.review_status='UNREVIEWED'
          and v.admission='RESEARCH_ONLY'
        from backtest_results r join research_datasets d on d.digest=r.dataset
        join research_hypotheses h on h.id=r.hypothesis_id
        join strategy_versions v using(strategy_id,version) where h.id=?
        """,
            Boolean.class,
            report.hypothesis()));
  }

  @Test
  void validatesThenAdvancesWithoutUsingFinalHoldoutToSelect() {
    var experiment = new Experiment("Окна", series(200), 100000);
    var variants = List.of(BREAK, new Spec(Id.BREAKOUT, 1, 20));
    var stability = tools.evaluateParameters(experiment, variants);
    assertTrue(stability.bestPct().compareTo(stability.worstPct()) >= 0);
    var report = tools.walkForward(experiment, variants);
    assertEquals(6, report.results().size());
    assertEquals(120, report.results().get(2).range().from());
    assertEquals(160, report.results().get(2).range().until());
    assertEquals(160, report.results().getLast().range().from());
    assertEquals(Backtester.Phase.OUT_OF_SAMPLE, report.results().getLast().range().phase());
    assertEquals(
        6,
        db.queryForObject(
            "select count(*) from backtest_results where hypothesis_id=?",
            Integer.class,
            report.hypothesis()));
    assertThrows(
        IllegalArgumentException.class,
        () -> tools.compareStrategies(experiment, Collections.nCopies(9, BREAK)));
  }

  @Test
  void blockedVersionCannotBeSavedAsResearch() {
    db.update("update strategy_versions set admission='BLOCKED' where strategy_id='BREAKOUT'");
    assertThrows(
        IllegalStateException.class,
        () -> tools.runBacktest(new Experiment("Блокировка", series(180), 100000), BREAK));
  }

  @Test
  void changedDefinitionRequiresNewVersion() {
    db.update("update strategy_versions set definition='{}' where strategy_id='BREAKOUT'");
    assertThrows(
        IllegalStateException.class,
        () -> tools.runBacktest(new Experiment("Изменение версии", series(180), 100000), BREAK));
  }
}
