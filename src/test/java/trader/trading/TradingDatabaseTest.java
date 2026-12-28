package trader.trading;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties.*;
import trader.market.*;
import trader.portfolio.*;
import trader.trading.repository.CycleRepository;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class TradingDatabaseTest {
  @MockitoBean TradingScheduler backgroundScheduler;
  @Autowired TradingEngine engine;
  @Autowired PortfolioRepository portfolios;
  @Autowired JdbcTemplate db;

  @Autowired DecisionRepository decisions;

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentReservationsShareOneRemainingSlot() throws Exception {
    String id = "budget " + java.util.UUID.randomUUID() + " Каскад";
    portfolios.init(id, 100000);
    var barrier = new CyclicBarrier(2);
    Callable<Boolean> request = () -> {
      barrier.await(5, TimeUnit.SECONDS);
      return decisions.reserve(id, Model.LITE.id, Mode.CASCADE, 10000, 1536).isPresent();
    };
    try (var workers = Executors.newFixedThreadPool(2)) {
      decisions.tokens(decisions.start(id, Model.LITE.id), 3464);
      var first = workers.submit(request);
      var second = workers.submit(request);
      assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertEquals(5000, decisions.usedByStrategy(1536, Mode.CASCADE));
      assertEquals(0, decisions.usedByStrategy(1536, Mode.SINGLE));
    } finally {
      db.update("delete from decisions where portfolio=?", id);
      db.update("delete from portfolios where id=?", id);
    }
  }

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

  @Autowired OrderService orders;
  @Autowired trader.config.TradingProperties options;

  @Test
  void pendingPaperOrderIsRecoveredOnceFromPersistedState() {
    String id = options.id(Market.STOCK, Mode.ALGO);
    var portfolio = new Portfolio(100000);
    portfolio.update(300, java.time.LocalDate.now());
    portfolio.recordCandle(42);
    var order = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertTrue(portfolios.reserve(id, portfolio, order, true));
    portfolios.init(id, 100000);
    orders.reconcile();
    var recovered = portfolios.load(id);
    assertEquals(42, recovered.candle());
    assertEquals(10, recovered.qty().doubleValue());
    assertEquals(96993.997, recovered.cash().doubleValue(), 0.00001);
    orders.reconcile();
    assertEquals(recovered.cash(), portfolios.load(id).cash());
    assertTrue(portfolios.pending(id).isEmpty());
    assertEquals(1, db.queryForObject(
        "select count(*) from orders o join trades t on t.order_id=o.id where o.id=? and o.status='FILLED'",
        Integer.class, order.key()));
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
