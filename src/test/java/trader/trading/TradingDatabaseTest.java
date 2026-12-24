package trader.trading;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import trader.config.TradingProperties.*;
import trader.market.*;
import trader.portfolio.*;
import trader.trading.repository.CycleRepository;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class TradingDatabaseTest {
  @Autowired TradingEngine engine;
  @Autowired PortfolioRepository portfolios;
  @Autowired JdbcTemplate db;

  @Test
  void duplicateAndStop() {
    String id = "ДЕМО проверка";
    portfolios.init(id, 100000);
    var buy =
        new MarketDataService.MarketSnapshot(
            1, new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY));
    engine.step(id, Market.STOCK, Mode.CASCADE, buy);
    engine.step(id, Market.STOCK, Mode.CASCADE, buy);
    assertEquals(40, portfolios.load(id).qty().doubleValue());
    assertEquals(
        2,
        db.queryForObject("select count(*) from decisions where portfolio=?", Integer.class, id));
    engine.step(
        id,
        Market.STOCK,
        Mode.CASCADE,
        new MarketDataService.MarketSnapshot(
            2, new TechnicalIndicators(270, 20, 301, 299, 2, 1, Side.HOLD)));
    assertEquals(0, portfolios.load(id).qty().doubleValue());
    assertTrue(portfolios.load(id).cash().doubleValue() < 99000);
    assertEquals(
        2, db.queryForObject("select count(*) from orders where portfolio=?", Integer.class, id));
  }

  @Autowired CycleRepository cycles;

  @Test
  void sellWithoutPositionStillGetsAiAssessmentAndHistory() {
    String id = "ДЕМО без позиции";
    portfolios.init(id, 100000);
    var data = new TechnicalIndicators(280, 40, 290, 295, -5, -2, Side.SELL);
    var result =
        engine.step(id, Market.STOCK, Mode.SINGLE, new MarketDataService.MarketSnapshot(12, data));
    assertEquals(Side.SELL, result.decision());
    assertEquals("Нет позиции для продажи", result.outcome());
    assertEquals(
        1,
        db.queryForObject("select count(*) from decisions where portfolio=?", Integer.class, id));
    assertEquals(
        0, db.queryForObject("select count(*) from orders where portfolio=?", Integer.class, id));
    var hold =
        engine.step(
            id,
            Market.STOCK,
            Mode.SINGLE,
            new MarketDataService.MarketSnapshot(
                13, new TechnicalIndicators(281, 50, 280, 280, 0, 0, Side.HOLD)));
    assertEquals(Side.HOLD, hold.decision());
    var now = Instant.now();
    cycles.save(new CycleReport(now, now.plusSeconds(900), List.of(result, hold), false));
    assertEquals(List.of(result, hold), cycles.latest().orElseThrow().results());
  }

  @Test
  void sameCandleKeepsDecisionWithoutSecondRequest() {
    String id = "ДЕМО повтор";
    portfolios.init(id, 100000);
    var snapshot =
        new MarketDataService.MarketSnapshot(
            1, new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY));
    var first = engine.step(id, Market.STOCK, Mode.SINGLE, snapshot);
    cycles.save(new CycleReport(Instant.now(), null, List.of(first), false));
    var repeated = engine.step(id, Market.STOCK, Mode.SINGLE, snapshot);
    assertEquals(Side.BUY, repeated.decision());
    assertEquals("Свеча уже обработана", repeated.outcome());
    assertEquals(
        1,
        db.queryForObject("select count(*) from decisions where portfolio=?", Integer.class, id));
    assertEquals(
        1, db.queryForObject("select count(*) from orders where portfolio=?", Integer.class, id));
  }
}
