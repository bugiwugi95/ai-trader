package trader.shadow.service;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import trader.config.TradingProperties;
import trader.market.client.SberMarket;
import trader.market.service.SberHistory;
import trader.shadow.model.TradingPlan;
import trader.telegram.client.TelegramClient;
import trader.trading.scheduler.TradingScheduler;

/** Explicitly selected, quota-gated diagnostic. No trading scheduler or Telegram connection. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=${TEST_DB_URL}",
      "agent.demo=false",
      "agent.modes=ALGO",
      "agent.markets=STOCK",
      "agent.multi-paper=false",
      "agent.stock-sandbox=false",
      "agent.crypto-testnet=false",
      "agent.trading.lite=${SHADOW_APPROVED_PER_MODEL}",
      "agent.trading.max=${SHADOW_APPROVED_PER_MODEL}",
      "agent.trading.ultra=${SHADOW_APPROVED_PER_MODEL}",
      "agent.research.pro=${SHADOW_APPROVED_PER_MODEL}"
    })
@EnabledIfEnvironmentVariable(
    named = "TEST_DB_URL",
    matches = "jdbc:postgresql://localhost:[0-9]+/official_diagnostic")
@EnabledIfEnvironmentVariable(named = "SHADOW_CONFIRMED_FREE_QUOTA", matches = "YES")
@EnabledIfEnvironmentVariable(named = "SHADOW_APPROVED_PER_MODEL", matches = "[1-9][0-9]{0,5}")
@EnabledIfEnvironmentVariable(named = "OFFICIAL_ACCESS_APPROVED", matches = "YES")
class OfficialDiagnostic {
  @MockitoBean TradingScheduler background;
  @MockitoBean TelegramClient telegram;
  @Autowired Agents agents;
  @Autowired ShadowBook book;
  @Autowired SberHistory history;

  @Test
  void officialSession() throws Exception {
    if (System.getenv("CI") != null
        || System.getenv("TELEGRAM_BOT_TOKEN") != null
        || !history.file().isBlank()
        || book.paperMode()) throw new IllegalStateException();
    int rounds = Integer.parseInt(System.getenv().getOrDefault("DIAGNOSTIC_ROUNDS", "1"));
    if (rounds < 1 || rounds > 60) throw new IllegalArgumentException();
    var db = book.memory().db();
    book.portfolios().init(book.portfolio(), 100000, TradingProperties.Mode.MULTI_AGENT);
    long generation =
        db.queryForObject(
            "update settings set running=true,generation=generation+1 returning generation",
            Long.class);
    try {
      book.plans().recover(book.paperMode());
      var end = Instant.now().plusSeconds(120);
      while (true) {
        try {
          book.market().view(Instant.now());
          break;
        } catch (IllegalStateException unavailable) {
          if (Instant.now().isAfter(end)) throw unavailable;
          Thread.sleep(1000);
        }
      }
      var data = history.load(Instant.now(), SberMarket.Frame.M5);
      if (!data.source().equals("TINVEST:SBER")) throw new IllegalStateException();
      for (int i = 0; i < rounds; i++) {
        agents.observe(book.snapshot("DIAGNOSTIC"));
        agents.research(book.snapshot("DIAGNOSTIC"), data);
        book.propose(book.snapshot("DIAGNOSTIC"), agents);
        book.plans()
            .live()
            .ifPresent(
                row -> book.plans().end(row.plan(), TradingPlan.State.CANCELLED, "DIAGNOSTIC"));
        var runtime = Runtime.getRuntime();
        System.out.printf(
            "round=%d heap_bytes=%d%n", i + 1, runtime.totalMemory() - runtime.freeMemory());
        if (i + 1 < rounds) Thread.sleep(60000);
      }
    } finally {
      db.update("update settings set running=false,generation=generation+1");
      book.plans().recover(book.paperMode());
      db.queryForList(
              """
          select a.model,count(*) attempts,count(*) filter(where trust not in ('PENDING','REJECTED')) valid_contract,
            sum(tokens) tokens,count(*) filter(where tokens is null) unknown,
            percentile_cont(array[0.5,0.95]) within group(order by extract(epoch from available-started)*1000) latency_ms
          from agent_memory a left join decisions d on d.snapshot_id=a.snapshot and d.model=a.model
          where a.generation=? group by a.model
          """,
              generation)
          .forEach(System.out::println);
      System.out.println(
          db.queryForMap(
              """
          select percentile_cont(array[0.5,0.95]) within group(order by extract(epoch from m.available-u.started)*1000)
            ultra_max_ms,count(*) reviewed,count(*) filter(where m.result->>'verdict'='APPROVE') approved
          from agent_memory u join agent_memory m on m.plan_snapshot=u.snapshot
          where u.generation=? and u.role='TRADER' and m.role='REVIEWER'
          """,
              generation));
    }
  }
}
