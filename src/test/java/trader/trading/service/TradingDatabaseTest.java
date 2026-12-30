package trader.trading.service;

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
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.model.TechnicalIndicators;
import trader.market.service.MarketDataService;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.PortfolioRepository;
import trader.research.repository.ResearchRepository;
import trader.telegram.repository.TelegramUpdateRepository;
import trader.trading.dto.CycleReport;
import trader.trading.repository.CycleRepository;
import trader.trading.scheduler.TradingScheduler;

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
  void differentModelsIgnoreOldSharedLimit() throws Exception {
    String id = "shared " + java.util.UUID.randomUUID();
    portfolios.init(id, 100000);
    var barrier = new CyclicBarrier(2);
    db.update("insert into ai_limits values('TRADING',1536)");
    try (var workers = Executors.newFixedThreadPool(2)) {
      var jobs = java.util.stream.Stream.of(Model.LITE, Model.MAX)
          .map(model -> workers.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return decisions.reserve(id, model.id, null, Purpose.TRADING,
                5000, 1536, null).isPresent();
          })).toList();
      for (var job : jobs) assertTrue(job.get(10, TimeUnit.SECONDS));
      assertEquals(3072, decisions.used());
    } finally {
      db.update("delete from ai_limits where budget='TRADING'");
      db.update("delete from decisions where portfolio=?", id);
      db.update("delete from portfolios where id=?", id);
    }
  }


  @Test
  void transactionalRepositoriesAreProxied(
      @Autowired ResearchRepository research, @Autowired TelegramUpdateRepository updates) {
    for (var bean : List.of(portfolios, decisions, research, updates)) {
      assertTrue(bean instanceof org.springframework.aop.framework.Advised);
      var proxy = (org.springframework.aop.framework.Advised) bean;
      assertTrue(
          java.util.Arrays.stream(proxy.getAdvisors())
              .anyMatch(
                  a ->
                      a.getAdvice()
                          instanceof
                          org.springframework.transaction.interceptor.TransactionInterceptor),
          bean.getClass().getName());
    }
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentReservationsShareOneRemainingSlot() throws Exception {
    String id = "budget " + java.util.UUID.randomUUID() + " Каскад";
    portfolios.init(id, 100000);
    var barrier = new CyclicBarrier(2);
    Callable<Boolean> request =
        () -> {
          barrier.await(5, TimeUnit.SECONDS);
          return decisions
              .reserve(id, Model.LITE.id, Mode.CASCADE, Purpose.TRADING, 5000, 1536, null)
              .isPresent();
        };
    try (var workers = Executors.newFixedThreadPool(2)) {
      decisions.tokens(
          decisions.start(id, Model.LITE.id, Mode.CASCADE, Purpose.TRADING, 1536, null), 3464);
      var first = workers.submit(request);
      var second = workers.submit(request);
      assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertEquals(5000, decisions.used(Model.LITE.id, Purpose.TRADING));
      assertEquals(0, decisions.used(Model.LITE.id, Purpose.RESEARCH));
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
  @Autowired TradingProperties options;

  @Test
  void stoppedGenerationCannotSettleAfterResume() {
    String id = options.id(Market.STOCK, Mode.ALGO);
    var portfolio = portfolios.load(id);
    portfolio.update(300, java.time.LocalDate.now());
    var order = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertTrue(portfolios.reserve(id, portfolio, order, true));
    db.update("update settings set generation=generation+1,running=true");
    orders.reconcile();
    assertTrue(portfolios.pending(id).isEmpty());
    assertEquals(0, portfolios.load(id).qty().signum());
    assertEquals(
        "CANCELLED",
        db.queryForObject("select status from orders where id=?", String.class, order.key()));
  }

  @Test
  void pendingPaperOrderIsRecoveredOnceFromPersistedState() {
    String id = options.id(Market.STOCK, Mode.ALGO);
    var portfolio = portfolios.load(id);
    portfolio.update(300, java.time.LocalDate.now());
    portfolio.recordCandle(42);
    var order = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertTrue(portfolios.reserve(id, portfolio, order, true));
    portfolios.init(id, 100000);
    orders.reconcile();
    var recovered = portfolios.load(id);
    assertEquals(42, recovered.candle());
    assertEquals(10, recovered.qty().doubleValue());
    assertEquals(96998.19985, recovered.cash().doubleValue(), 0.00001);
    orders.reconcile();
    assertEquals(recovered.cash(), portfolios.load(id).cash());
    assertTrue(portfolios.pending(id).isEmpty());
    assertEquals(
        1,
        db.queryForObject(
            "select count(*) from orders o join trades t on t.order_id=o.id where o.id=? and o.status='FILLED'",
            Integer.class,
            order.key()));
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

  @Test
  void protectiveExitInsideOpeningCandleDoesNotReenterOrAskAgain() {
    String id = "unrelated name Алго";
    portfolios.init(id, 100000, Mode.SINGLE);
    var entry =
        new MarketDataService.MarketSnapshot(
            13, new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY));
    var drop =
        new MarketDataService.MarketSnapshot(
            13, new TechnicalIndicators(270, 20, 301, 299, 2, 1, Side.BUY));
    engine.step(id, Market.STOCK, Mode.SINGLE, entry);
    assertEquals(PositionSide.LONG, portfolios.load(id).positionSide());
    var stale = portfolios.load(id);
    assertEquals(Side.SELL, engine.step(id, Market.STOCK, Mode.SINGLE, drop).decision());
    engine.step(id, Market.STOCK, Mode.SINGLE, drop);
    engine.step(id, Market.STOCK, Mode.SINGLE, entry);
    assertEquals(PositionSide.FLAT, portfolios.load(id).positionSide());
    assertThrows(IllegalStateException.class, () -> portfolios.claim(id, stale, true));
    assertEquals(
        List.of("CLOSE", "OPEN_LONG"),
        db.queryForList(
            """
        select action from orders join trades on order_id=id
        where portfolio=? and candle=13 order by action
        """,
            String.class,
            id));
    assertEquals(
        List.of("SINGLE"),
        db.queryForList(
            "select mode_id from decisions where portfolio=? and snapshot_id=?",
            String.class,
            id,
            entry.id()));
  }

  @Test
  void switchingExecutionModeFencesOldWorkWithoutChangingControlsOrBudgets() {
    db.update("""
        update settings set running=true, halted=false, algo_enabled=true,
          shadow_enabled=false, multi_paper=true where id=1
        """);
    db.update("insert into ai_limits values ('PRO',100000) on conflict do nothing");
    var limits = decisions.limits();
    long generation = db.queryForObject("select generation from settings", Long.class);
    portfolios.configure(options);
    assertEquals(generation + 1, db.queryForObject("select generation from settings", Long.class));
    assertTrue(portfolios.running());
    assertFalse(portfolios.algoDisabled());
    assertFalse(portfolios.shadowRunning());
    assertEquals(limits, decisions.limits());
    db.update("update settings set running=false, halted=true, multi_paper=true");
    portfolios.configure(options);
    assertFalse(portfolios.running());
    assertTrue(portfolios.halted());
  }

  @Test
  void disabledMultiAgentDoesNotTradeOrSpend() {
    String id = options.id(Market.STOCK, Mode.MULTI_AGENT);
    portfolios.init(id, 100000, Mode.MULTI_AGENT);
    engine.step(
        id,
        Market.STOCK,
        Mode.MULTI_AGENT,
        new MarketDataService.MarketSnapshot(
            1, new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY)));
    assertEquals(PositionSide.FLAT, portfolios.load(id).positionSide());
    assertEquals(
        0,
        db.queryForObject("select count(*) from decisions where portfolio=?", Integer.class, id));
  }

  @Test
  void midnightDoesNotReleaseOutstandingReservations() {
    var m = Model.PRO.id;
    long id = decisions.start(null, m, Mode.SINGLE, Purpose.TRADING, 2500, null);
    db.update(
        "update decisions set at_time=date_trunc('day',now(),'Europe/Moscow')-interval '1 second' where id=?",
        id);
    var restarted = new DecisionRepository(db);
    assertEquals(2500, restarted.used(m, Purpose.TRADING));
    assertTrue(
        decisions.reserve(null, m, Mode.SINGLE, Purpose.TRADING, 3000, 1500, null).isEmpty());
    decisions.tokens(id, 1234);
    assertEquals(1234, restarted.used(m, Purpose.TRADING));
  }

  @Test
  void unknownCostCountsAcrossPurposes() {
    String id = options.id(Market.STOCK, Mode.SINGLE);
    portfolios.init(id, 100000, Mode.SINGLE);
    String model = Model.PRO.id;
    long key =
        decisions
            .reserve(id, model, Mode.SINGLE, Purpose.TRADING, 20000, 15000, null)
            .orElseThrow();
    var restarted = new DecisionRepository(db);
    assertEquals(15000, restarted.used(model, Purpose.TRADING));
    assertTrue(
        decisions
            .reserve(id, model, Mode.CASCADE, Purpose.TRADING, 20000, 5001, null)
            .isEmpty());
    assertTrue(
        decisions
            .reserve(null, model, Mode.MULTI_AGENT, Purpose.RESEARCH, 20000, 5001, null)
            .isEmpty());
    decisions.tokens(key, 99);
    assertEquals(99, restarted.used(model, Purpose.TRADING));
    assertThrows(IllegalStateException.class, () -> decisions.tokens(key, 1));
    db.update(
        "update decisions set at_time=now()-interval '2 days',accounted_at=now()-interval '2 days' where id=?",
        key);
    assertEquals(0, restarted.used(model, Purpose.TRADING));
    assertEquals(0, restarted.used(model, Purpose.RESEARCH));
  }

  @Test
  void expiredDecisionStoppedGenerationAndReplacedInstanceCannotReserve() {
    String id = options.id(Market.STOCK, Mode.ALGO);
    var p = portfolios.load(id);
    p.update(300, java.time.LocalDate.now());
    p.recordCandle(50);
    var buy = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertFalse(
        portfolios.reserve(
            id,
            p,
            new PortfolioRepository.PendingOrder(
                buy.key(), Side.BUY, 10, null, null, Instant.EPOCH),
            true));
    db.update("update settings set generation=generation+1,running=true");
    assertFalse(portfolios.reserve(id, p, buy, false));
    var fresh = portfolios.load(id);
    db.update("update settings set owner_id=?", java.util.UUID.randomUUID());
    assertFalse(engine.active());
    assertFalse(portfolios.reserve(id, fresh, buy, true));
    assertTrue(portfolios.pending(id).isEmpty());
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void twoWritersCannotFillTwice() throws Exception {
    String id = "race " + java.util.UUID.randomUUID();
    portfolios.init(id, 100000, Mode.ALGO);
    var barrier = new CyclicBarrier(2);
    Callable<Boolean> attempt =
        () -> {
          var p = portfolios.load(id);
          p.update(300, java.time.LocalDate.now());
          p.recordCandle(1);
          var order =
              new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
          barrier.await(5, TimeUnit.SECONDS);
          if (!portfolios.reserve(id, p, order, true)) return false;
          portfolios.settle(id, p, order, new Portfolio.OrderFill(10, 300, 3));
          return true;
        };
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(attempt);
      var second = workers.submit(attempt);
      assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertEquals(96997, portfolios.load(id).cash().doubleValue());
      assertEquals(
          1,
          db.queryForObject(
              "select count(*) from trades join orders on order_id=id where portfolio=?",
              Integer.class,
              id));
    } finally {
      db.update(
          "delete from trades where order_id in (select id from orders where portfolio=?)", id);
      db.update("delete from orders where portfolio=?", id);
      db.update("delete from history where portfolio=?", id);
      db.update("delete from portfolios where id=?", id);
    }
  }

  @Test
  void cancelledIntentCannotBeReplayedButDistinctIntentInSameCandleCan() {
    String id = options.id(Market.STOCK, Mode.ALGO);
    var p = portfolios.load(id);
    p.update(300, java.time.LocalDate.now());
    p.recordCandle(102);
    var snapshot =
        new MarketDataService.MarketSnapshot(
            102, new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY));
    var first = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertTrue(portfolios.reserve(id, p, first, true));
    db.update(
        "update orders set submitted_by=? where id=?", java.util.UUID.randomUUID(), first.key());
    orders.reconcile();
    assertEquals(
        "CANCELLED",
        db.queryForObject("select status from orders where id=?", String.class, first.key()));
    assertEquals(100000, portfolios.load(id).cash().doubleValue());
    assertFalse(portfolios.reserve(id, portfolios.load(id), first, true));
    var second = new PortfolioRepository.PendingOrder(java.util.UUID.randomUUID(), Side.BUY, 10);
    assertTrue(portfolios.reserve(id, portfolios.load(id), second, true));
    db.update("update orders set valid_until=now()-interval '1 minute' where id=?", second.key());
    orders.reconcile();
    assertTrue(portfolios.pending(id).isEmpty());
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from trades where order_id in (?,?)",
            Integer.class,
            first.key(),
            second.key()));
    assertTrue(
        orders
            .execute(
                id,
                portfolios.load(id),
                Market.STOCK,
                Mode.ALGO,
                Side.BUY,
                10,
                true,
                "новое намерение",
                snapshot,
                Instant.now().plusSeconds(20))
            .startsWith("Исполнено"));
    var retry = portfolios.load(id);
    assertFalse(
        orders
            .execute(
                id,
                retry,
                Market.STOCK,
                Mode.ALGO,
                Side.BUY,
                10,
                true,
                "повтор",
                snapshot,
                Instant.now().plusSeconds(20))
            .startsWith("Исполнено"));
    assertEquals(10, portfolios.load(id).qty().doubleValue());
  }

  @Test
  void budgetsDefaultToZero() {
    for (var model : Model.values())
      assertEquals(0, options.tokenLimit(model));
  }
}
