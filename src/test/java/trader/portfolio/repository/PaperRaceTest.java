package trader.portfolio.repository;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import trader.broker.service.PaperTradingService;
import trader.config.TradingProperties.*;
import trader.market.client.MarketDataProvider.Quote;
import trader.market.client.SberMarket.Frame;
import trader.research.strategy.StrategyRegistry.*;
import trader.shadow.model.TradingPlan;
import trader.shadow.model.TradingPlan.*;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
class PaperRaceTest {
  @Autowired PortfolioRepository repository;
  @Autowired PaperTradingService paper;
  @Autowired JdbcTemplate db;
  @MockitoBean TradingScheduler background;

  @Test
  void concurrentProtectiveBuysSettleShortOnlyOnce() throws Exception {
    var id = "race-" + UUID.randomUUID();
    var key = UUID.randomUUID();
    var snapshot = UUID.randomUUID();
    var before = db.queryForMap("select running,multi_paper from settings");
    try {
      db.update("update settings set running=true,multi_paper=true");
      repository.init(id, 100000, Mode.MULTI_AGENT);
      var account = repository.load(id);
      account.update(300, LocalDate.now());
      account.apply(TradeAction.OPEN_SHORT, paper.execute(Side.SELL, 40, account.mark()));
      account.opened(key, Instant.now().minusSeconds(10).toEpochMilli());
      repository.claim(id, account, false);
      db.update(
          """
          insert into agent_memory(snapshot,role,model,prompt_version,skills,facts,generation,expires)
          select ?,'TRADER','FIXTURE',2,'{}','{}',generation,now() from settings
          """,
          snapshot);
      var proposal =
          new Proposal(
              new Spec(Id.BREAKOUT, 2, 5),
              Frame.M1,
              TradeAction.OPEN_SHORT,
              BigDecimal.valueOf(299),
              BigDecimal.valueOf(301),
              180,
              12);
      var plan =
          new TradingPlan(
              key,
              1,
              snapshot,
              "SBER",
              proposal,
              1,
              2,
              "entry",
              "exit",
              "cancel",
              Instant.now().minusSeconds(1),
              new Limits(.15, .03, .1, .03, .06, .001, .001),
              1,
              true);
      db.update("update settings set running=false,multi_paper=false,generation=generation+1");
      var barrier = new CyclicBarrier(2);
      Callable<Boolean> attempt =
          () -> {
            var current = repository.load(id);
            current.update(320, LocalDate.now());
            barrier.await(5, TimeUnit.SECONDS);
            return repository.executePlan(
                id,
                current,
                plan,
                new Quote(320, Instant.now()),
                paper.execute(Side.BUY, 40, current.mark()),
                "STOP",
                null);
          };
      try (var pool = Executors.newFixedThreadPool(2)) {
        var a = pool.submit(attempt);
        var b = pool.submit(attempt);
        assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
      }
      var flat = repository.load(id);
      assertEquals(PositionSide.FLAT, flat.positionSide());
      assertEquals(0, new BigDecimal("99185.11996").compareTo(flat.cash()));
      assertEquals(
          1,
          db.queryForObject(
              "select count(*) from trades t join orders o on o.id=t.order_id where o.portfolio=?",
              Integer.class,
              id));
    } finally {
      db.update(
          "delete from trades where order_id in (select id from orders where portfolio=?)", id);
      db.update("delete from orders where portfolio=?", id);
      db.update("delete from history where portfolio=?", id);
      db.update("delete from portfolios where id=?", id);
      db.update("delete from agent_memory where snapshot=?", snapshot);
      db.update(
          "update settings set running=?,multi_paper=?",
          before.get("running"),
          before.get("multi_paper"));
    }
  }
}
