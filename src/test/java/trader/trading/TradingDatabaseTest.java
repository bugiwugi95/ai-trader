package trader.trading;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import trader.config.TradingProperties.*;
import trader.market.*;
import trader.portfolio.*;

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
}
