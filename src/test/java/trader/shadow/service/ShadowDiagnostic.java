package trader.shadow.service;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import trader.ai.client.GigaChatClient;
import trader.ai.service.GigaChatQueue;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.market.client.ShadowMarket;
import trader.research.service.Backtester.*;
import trader.trading.scheduler.TradingScheduler;

/** Explicit manual diagnostic only. Never discovered by the default Surefire patterns. */
@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "agent.demo=true"})
@EnabledIfEnvironmentVariable(
    named = "TEST_DB_URL",
    matches = "jdbc:postgresql://localhost:[0-9]+/shadow_diagnostic")
@EnabledIfEnvironmentVariable(named = "SHADOW_CONFIRMED_FREE_QUOTA", matches = "YES")
@EnabledIfEnvironmentVariable(named = "SHADOW_APPROVED_PER_MODEL", matches = "[1-9][0-9]{0,5}")
class ShadowDiagnostic {
  @MockitoBean TradingScheduler background;
  @Autowired Agents beans;
  @Autowired ShadowBook book;
  @Autowired GigaChatClient provider;

  @Test
  void fourCallsAtMost() throws Exception {
    if (System.getenv("CI") != null || System.getenv("TELEGRAM_BOT_TOKEN") != null)
      throw new IllegalStateException();
    long cap = Long.parseLong(System.getenv("SHADOW_APPROVED_PER_MODEL"));
    var cfg =
        new TradingProperties(
            false,
            15,
            Set.of(Market.STOCK),
            Set.of(Mode.MULTI_AGENT),
            false,
            false,
            Mode.ALGO,
            1000,
            Model.PRO,
            1,
            Map.of(Model.LITE, cap, Model.MAX, cap, Model.ULTRA, cap),
            Map.of(Model.PRO, cap),
            .75,
            14,
            12,
            26,
            9,
            30,
            70,
            .15,
            .03,
            .1,
            .03,
            .06,
            .001,
            .001);
    var fixture = new ShadowMarket();
    var memory = beans.memory();
    var agents =
        new Agents(
            memory,
            beans.catalog(),
            new GigaChatQueue(provider, cfg, beans.decisions()),
            cfg,
            beans.decisions(),
            beans.tools(),
            fixture.market);
    var shadow =
        new ShadowBook(
            memory,
            book.plans(),
            cfg,
            book.portfolios(),
            null,
            fixture.market,
            book.risk(),
            book.paper(),
            false);
    book.portfolios().init(shadow.portfolio(), 100000, Mode.MULTI_AGENT);
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 180; i++)
      bars.add(new Candle(Instant.ofEpochSecond(i * 60L), 200 + i, 201 + i, 200 + i, 201 + i, 100));
    memory.db().update("update settings set running=true,generation=generation+1");
    try {
      shadow.plans().recover(shadow.paperMode());
      fixture.quote(300, Instant.now());
      agents.observe(shadow.snapshot("SYNTHETIC_CONTROL"));
      fixture.quote(300, Instant.now());
      agents.analyze(shadow.snapshot("SYNTHETIC_CHART"));
      fixture.quote(300, Instant.now());
      agents.research(
          shadow.snapshot("SYNTHETIC_HISTORY"),
          new Dataset("SYNTHETIC", SberMarket.Frame.M1, bars));
      fixture.quote(300, Instant.now());
      shadow.propose(shadow.snapshot("SYNTHETIC_PLAN"), agents);
    } finally {
      memory.db().update("update settings set running=false,generation=generation+1");
      shadow.plans().recover(shadow.paperMode());
    }
  }
}
