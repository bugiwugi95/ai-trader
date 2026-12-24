package trader.trading;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import trader.config.Options.*;
import trader.market.*;
import trader.portfolio.*;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class DatabaseTest {
  @Autowired Engine engine;
  @Autowired Ledger ledger;
  @Autowired JdbcTemplate db;

  @Test
  void duplicateAndStop() {
    String id = "ДЕМО проверка";
    ledger.init(id, 100000);
    var buy = new Quotes.Snapshot(1, new Indicators(300, 55, 301, 299, 2, 1, Side.BUY));
    engine.step(id, Market.STOCK, Mode.CASCADE, buy);
    engine.step(id, Market.STOCK, Mode.CASCADE, buy);
    assertEquals(40, ledger.load(id).qty().doubleValue());
    assertEquals(
        2,
        db.queryForObject("select count(*) from decisions where portfolio=?", Integer.class, id));
    engine.step(
        id,
        Market.STOCK,
        Mode.CASCADE,
        new Quotes.Snapshot(2, new Indicators(270, 20, 301, 299, 2, 1, Side.HOLD)));
    assertEquals(0, ledger.load(id).qty().doubleValue());
    assertTrue(ledger.load(id).cash().doubleValue() < 99000);
    assertEquals(
        2, db.queryForObject("select count(*) from orders where portfolio=?", Integer.class, id));
  }
}
