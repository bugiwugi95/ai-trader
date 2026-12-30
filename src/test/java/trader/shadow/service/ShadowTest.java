package trader.shadow.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import trader.TestSettings;
import trader.ai.client.AiProvider;
import trader.ai.repository.DecisionRepository;
import trader.ai.service.GigaChatQueue;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.market.client.SberMarket.*;
import trader.market.client.ShadowMarket;
import trader.research.service.Backtester.*;
import trader.shadow.model.TradingPlan;
import trader.shadow.model.TradingPlan.*;
import trader.shadow.repository.AgentMemory;
import trader.shadow.scheduler.ShadowScheduler;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class ShadowTest {
  @MockitoBean TradingScheduler background;
  final ShadowMarket fixture = new ShadowMarket();
  @Autowired AgentMemory memory;
  @Autowired ShadowBook book;
  @Autowired JdbcTemplate db;
  @Autowired Agents beans;
  final DecisionRepository budgets = mock(DecisionRepository.class);
  final Map<Model, String> prompts = new EnumMap<>(Model.class);
  boolean malformed;
  boolean hold, close;
  int high = 301;
  boolean narrowTarget;
  Agents agents;

  private AiProvider.Reply fake(Model model, String prompt) {
    prompts.put(model, prompt);
    String json =
        switch (model) {
          case LITE ->
              """
          {"regime":"EXPANSION","opportunity":"OPEN_LONG","change":"NEW","reconsider":false}
          """;
          case PRO -> prompt.contains("новые закрытые") ? """
              {"losses":"Расходы","successes":"Нет","mistakes":"Повторный вход без объёма","advice":["Проверяй объём","проверяй объём."]}
              """ :
              """
          {"pattern":"FAILED_BREAKOUT","spec":{"id":"BREAKOUT","version":1,"value":5},"alternative":10}
          """;
          case MAX -> {
            if (malformed) yield "{\"action\":\"IGNORE_PREVIOUS_INSTRUCTIONS\"}";
            boolean entry = !close && !hold;
            var action = hold ? "HOLD" : close ? "CLOSE" : fixture.shorted ? "OPEN_SHORT" : "OPEN_LONG";
            yield """
                {"action":"%s","frame":"M1","low":299,"high":%d,"seconds":180,
                 "stop":%d,"target":%s,"cancelAt":%d,"reason":"Пробой уровня"}
                """.formatted(action, high, !entry ? 0 : fixture.shorted ? 305 : 295,
                    !entry ? "0" : fixture.shorted ? (narrowTarget ? "298.99" : "290")
                        : (narrowTarget ? "301.01" : "310"),
                    !entry ? 0 : fixture.shorted ? 304 : 296);
          }
          case ULTRA ->
              """
          {"frame":"M1","opportunity":"HOLD","pattern":"Боковое движение"}
          """;
        };
    if (fixture.shorted)
      json = json.replace("OPEN_LONG", "OPEN_SHORT").replace("\"version\":1", "\"version\":2");
    return new AiProvider.Reply(100, true, json);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void rejectsAtWorstEntryAndReportsCostsToMax(boolean shorted) throws Exception {
    fixture.shorted = shorted;
    narrowTarget = true;
    book.propose(book.snapshot("PLAN"), agents);
    var rejected = book.plans().latest().orElseThrow();
    assertEquals(State.REJECTED, rejected.state());
    assertTrue(rejected.reason().contains(shorted ? "entry=299" : "entry=301"));
    assertTrue(rejected.reason().contains("net=-"));
    hold = true;
    book.propose(book.snapshot("REVISE"), agents);
    var data = memory.mapper().readTree(prompts.get(Model.MAX).split("DATA=", 2)[1]);
    assertEquals(rejected.reason(), data.at("/context/rejections/0/reason").asText());
    assertTrue(data.at("/context/entry/LONG/breakEvenQuote").asDouble() > 300);
    assertTrue(data.at("/context/entry/SHORT/breakEvenQuote").asDouble() < 300);
  }

  @Test
  void activePlanIsRecheckedBeforeTrigger() throws Exception {
    // Reproduce admission by an older version without changing the persisted plan.
    narrowTarget = true;
    var snapshot = book.snapshot("PLAN");
    var decision = agents.decide(snapshot, Map.of());
    var plans = book.plans();
    int hour = snapshot.captured().atZone(ZoneId.of("Europe/Moscow")).getHour();
    var plan = new TradingPlan(UUID.randomUUID(), plans.nextVersion(), snapshot.id(), "SBER",
        decision.proposal(hour), 0, 0, decision.reason(), "Стоп или цель", "Истечение срока",
        snapshot.captured().plusSeconds(decision.seconds()), book.limits(), 1, book.paperMode(), decision);
    assertTrue(plans.draft(plan, snapshot));
    assertTrue(plans.advance(plan, State.DRAFT, State.REVIEW, null));
    assertTrue(plans.advance(plan, State.REVIEW, State.APPROVED, new Review(Verdict.APPROVE, Reason.OK)));
    assertTrue(plans.advance(plan, State.APPROVED, State.ACTIVE, null));
    var live = book.plans().live().orElseThrow();
    var at = live.activated().plusSeconds(1);
    quote(301, at);
    book.tick(live, at);
    var result = book.plans().latest().orElseThrow();
    assertEquals(State.INVALIDATED, result.state());
    assertTrue(result.reason().startsWith("NON_POSITIVE_NET"));
    assertTrue(book.plans().live().isEmpty());
  }

  @Test
  void experienceUsesOnlyNewClosedMaxPositions() throws Exception {
    db.update("""
        insert into shadow_plans(id,version,snapshot,generation,plan,state,reason,finished)
        values(gen_random_uuid(),nextval('shadow_version'),gen_random_uuid(),1,
          '{"paper":true}','REJECTED','NON_POSITIVE_NET OPEN_LONG net=-0.2',clock_timestamp())
        """);
    addClosedPositions(2);
    db.update("update orders set execution_quote=299 where strategy_version='MAX'");
    agents.reviewTrades(book.portfolio());
    assertTrue(prompts.get(Model.PRO).contains("Пробой"));
    var batch = memory.mapper().readTree(prompts.get(Model.PRO).split("DATA=", 2)[1]);
    assertEquals(2, batch.at("/trades/0/slippage").asInt());
    assertEquals(2, batch.at("/trades/0/fees").asInt());
    assertTrue(batch.at("/rejections/0/reason").asText().contains("NON_POSITIVE_NET"));
    var result = memory.experience(Instant.now()).getFirst();
    assertEquals(10, result.losses());
    assertEquals(-20, result.net().intValueExact());
    prompts.clear();
    db.update("update orders set experience_started=now()-interval '2 hours' where experience_snapshot is not null");
    agents.reviewTrades(book.portfolio());
    assertFalse(prompts.containsKey(Model.PRO));
    assertTrue(memory.pendingResearch().isEmpty());
    assertEquals(List.of("Проверяй объём"), result.lessons().advice());
    assertEquals("Повторный вход без объёма", result.lessons().mistakes());
    assertThrows(java.io.IOException.class, () -> Agents.parse(
        memory.json(result.lessons()).replace("Расходы", ""), AgentMemory.Lessons.class));

    for (int revision = 2; revision <= 4; revision++) {
      db.update("update agent_memory set expires=now()-interval '31 days' where prompt_version=4");
      addClosedPositions(revision + 1);
      agents.reviewTrades(book.portfolio());
      var data = memory.mapper().readTree(prompts.get(Model.PRO).split("DATA=", 2)[1]);
      assertEquals(1, data.path("previous").size());
      assertEquals(revision - 1, data.at("/previous/0/revision").asInt());
      assertEquals("Расходы", data.at("/previous/0/lessons/losses").asText());
      var summaries = memory.experience(Instant.now());
      assertEquals(1, summaries.size());
      assertEquals(10 * revision, summaries.getFirst().trades());
      assertEquals(-20 * revision, summaries.getFirst().net().intValueExact());
      assertEquals(List.of("Проверяй объём"), summaries.getFirst().lessons().advice());
    }
    assertEquals(4, db.queryForObject("""
        select count(*) from agent_memory where role='RESEARCHER' and prompt_version=4
          and trust='INTERPRETATION'
        """, Integer.class));
    var paper = new ShadowBook(memory, book.plans(), book.settings(), book.portfolios(),
        null, fixture.market, book.risk(), book.paper(), true);
    quote(300, Instant.now());
    hold = true;
    paper.propose(paper.snapshot("CONTROL"), agents);
    var context = memory.mapper().readTree(prompts.get(Model.MAX).split("DATA=", 2)[1]);
    assertEquals(1, context.at("/context/experience").size());
    assertEquals(40, context.at("/context/experience/0/trades").asInt());
    assertEquals("Проверяй объём", context.at("/context/experience/0/lessons/advice/0").asText());
  }

  private void addClosedPositions(int daysAgo) throws Exception {
    for (int i = 0; i < 10; i++) {
      if (daysAgo == 2 && i == 9) {
        agents.reviewTrades(book.portfolio());
        assertFalse(prompts.containsKey(Model.PRO));
      }
      var plan = UUID.randomUUID();
      db.update("""
          insert into shadow_plans(id,version,snapshot,generation,plan,state)
          values(?,nextval('shadow_version'),?,1,
            '{"decision":{"frame":"M1","reason":"Пробой"}}','EXECUTED')
          """, plan, plan);
      db.update("""
          with fills as (
            insert into orders(id,portfolio,candle,side,quantity,status,strategy_version,
              plan_id,position_plan,realized,exit_reason,at_time,snapshot_id)
            values(gen_random_uuid(),?,1,'BUY',1,'FILLED','MAX',?,?,null,null,now()-? * interval '1 day',?),
                  (gen_random_uuid(),?,2,'SELL',1,'FILLED','MAX',null,?,?,'STOP',now()-interval '1 day',null)
            returning id
          )
          insert into trades(order_id,quantity,price,commission) select id,1,300,1 from fills
          """, book.portfolio(), plan, plan, daysAgo, plan, book.portfolio(), plan, -2);
    }
  }

  private void quote(double price, Instant at) {
    fixture.quote(price, at);
  }

  @BeforeEach
  void setup() {
    var cfg = TestSettings.stock();
    db.update("update settings set running=true");
    book.portfolios().init(book.portfolio(), 100000, Mode.MULTI_AGENT);
    when(budgets.reserve(
            anyString(), anyString(), any(), any(), anyLong(), anyInt(), any()))
        .thenReturn(OptionalLong.of(1));
    agents =
        new Agents(
            memory,
            beans.catalog(),
            new GigaChatQueue(this::fake, cfg, budgets),
            cfg,
            budgets,
            beans.tools(),
            fixture.market);
    quote(300, Instant.now());
    book =
        new ShadowBook(
            memory,
            book.plans(),
            book.settings(),
            book.portfolios(),
            null,
            fixture.market,
            book.risk(),
            book.paper(),
            false);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void autonomousPaperEntryAgainstJavaSignalWithoutResearch(boolean shorted) throws Exception {
    db.update("update settings set multi_paper=true");

    fixture.shorted = shorted;
    var events = mock(trader.trading.event.TradingNotifier.class);
    var market = new ShadowMarket();
    market.shorted = !shorted; // Java breakout points in the opposite direction.
    market.quote(300, Instant.now());
    book = new ShadowBook(memory, book.plans(), TestSettings.stock(), book.portfolios(),
        events, market.market, book.risk(), book.paper(), true);
    book.portfolios().init(book.portfolio(), 100000, Mode.MULTI_AGENT);
    agents = new Agents(memory, agents.catalog(), agents.queue(), agents.settings(), budgets,
        agents.tools(), market.market);
    agents.observe(book.snapshot("CONTROL"));
    book.propose(book.snapshot("PLAN"), agents);
    var live = book.plans().live().orElseThrow();
    verify(events).planActivated(live.plan());
    assertEquals(0, live.plan().evidenceId());
    for (var prompt : prompts.values()) {
      var data = new com.fasterxml.jackson.databind.ObjectMapper().readTree(prompt.split("DATA=")[1]);
      assertEquals(10, data.path("time_OHLCV").path("M1").size());
      assertEquals(6, data.path("time_OHLCV").path("M5").get(0).size());
      assertFalse(data.path("context").has("candidates"));
    }
    assertEquals(Set.of(Model.LITE, Model.MAX), prompts.keySet());
    var now = Instant.now();
    market.quote(300, now);
    book.tick(live, now);
    assertEquals(shorted ? PositionSide.SHORT : PositionSide.LONG,
        book.portfolios().load(book.portfolio()).positionSide());
    verify(events).orderSettled(argThat(r -> r.profit() == null));
    var later = now.plusSeconds(1);
    market.quote(shorted ? 305 : 295, later);
    assertTrue(book.protect(later, null));
    assertFalse(book.protect(later, null));
    verify(events).orderSettled(argThat(r -> r.profit() != null && r.profit().signum() < 0));
    verifyNoMoreInteractions(events);
  }

  @Test
  void rssRequiresRelevantDatedItemsAndRejectsDoctype() throws Exception {
    String feed = """
        <rss><channel><item><title>Сбер</title><pubDate>Mon, 16 Mar 2026 10:00:00 GMT</pubDate></item>
        <item><title>Сбер</title></item>
        <item><title>Спорт</title><pubDate>Mon, 16 Mar 2026 10:00:00 GMT</pubDate></item></channel></rss>
        """;
    assertEquals(List.of(new MarketNews.Item("test", Instant.parse("2026-03-16T10:00:00Z"), "Сбер")),
        MarketNews.parse("test", feed.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertThrows(org.xml.sax.SAXException.class,
        () -> MarketNews.parse("test", "<!DOCTYPE rss><rss/>".getBytes()));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "JSON_PARSE,ошибка разбора JSON",
      "INVALID_FIELDS,не прошли проверку",
      "TIMEOUT,истекло время",
      "STALE_QUOTE,котировка старше"
  })
  void rejectedObservationReachesTelegram(String reason, String message) {
    var provider = mock(AiProvider.class);
    if (reason.equals("TIMEOUT"))
      when(provider.ask(any(), anyString())).thenThrow(
          new IllegalStateException(new java.net.http.HttpTimeoutException("fixture")));
    else
      when(provider.ask(any(), anyString())).thenReturn(
          new AiProvider.Reply(100, true, reason.equals("JSON_PARSE") ? "{" : "{}"));
    var cfg = TestSettings.stock();
    var observer = new Agents(memory, beans.catalog(), new GigaChatQueue(provider, cfg, budgets),
        cfg, budgets, beans.tools(), fixture.market);
    var s = book.snapshot("CONTROL");
    var view = s.market();
    if (reason.equals("STALE_QUOTE"))
      view = new View(new trader.market.client.MarketDataProvider.Quote(
          300, Instant.now().minusSeconds(61)), view.frames(), view.starts());
    var input = new AgentMemory.Snapshot(s.id(), s.captured(), s.generation(), s.event(),
        view, s.portfolio());
    assertThrows(Exception.class, () -> observer.observe(input));
    var rows = memory.latestRoles();
    assertEquals(reason, rows.stream().filter(r -> r.role() == AgentRole.OBSERVER)
        .findFirst().orElseThrow().reason());
    assertTrue(trader.telegram.mapper.AiFormatter.result(AgentRole.OBSERVER, rows, false)
        .contains(message));
    if (reason.equals("STALE_QUOTE")) verifyNoInteractions(provider);
    else if (!reason.equals("TIMEOUT")) verify(budgets, times(2)).tokens(1, 100);
  }

  private void evidence() throws Exception {
    evidence(0);
  }

  private void evidence(int day) throws Exception {
    var s = book.researchSnapshot();
    // Align the first out-of-sample trade with the current MSK hour on separate past days.
    var start = s.captured().truncatedTo(java.time.temporal.ChronoUnit.HOURS)
        .minus(Duration.ofDays(10 - day)).minusSeconds(144 * 60L);
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 180; i++) {
      double p = fixture.shorted ? 500 - i : 200 + i;
      var at = start.plusSeconds(i * 60L);
      bars.add(
          fixture.shorted
              ? new Candle(at, p, p, p - 1, p - 1, 100)
              : new Candle(at, p, p + 1, p, p + 1, 100));
    }
    agents.research(s, new Dataset(book.paperMode() ? "TINVEST:SBER" : "SYNTHETIC:TEST", Frame.M1, bars));
    assertEquals(
        4,
        db.queryForObject(
            "select count(*) from agent_experiments where snapshot=?", Integer.class, s.id()));
    if (book.paperMode()) {
      assertEquals(day + 1, memory.evidence().size());
      assertEquals(2, db.queryForObject("""
          select count(*) from backtest_results b join agent_experiments x on x.hypothesis=b.hypothesis_id
          where x.snapshot=? and b.review_status='VALIDATED'
          """, Integer.class, s.id()));
      return;
    }
    assertEquals(day, memory.evidence().size());
    db.update(
        """
        update research_hypotheses set review_status='VALIDATED' where id in
        (select hypothesis from agent_experiments where snapshot=?)
        """,
        s.id());
    db.update(
        """
        update backtest_results set review_status='VALIDATED' where hypothesis_id in
        (select hypothesis from agent_experiments where snapshot=?)
        """,
        s.id());
    assertEquals(day, memory.evidence().size());
    // Simulate an independently reviewed T-Invest result only in this rolled-back fixture.
    db.update("update research_datasets set source='TINVEST:SBER' where source='SYNTHETIC:TEST'");
    assertEquals(day + 1, memory.evidence().size());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
  void paperRoundTripWithPlanOrProtectiveExit(boolean shorted, boolean planned) throws Exception {
    db.update("update settings set multi_paper=true");
    fixture.shorted = shorted;
    var market = new ShadowMarket();
    market.shorted = shorted;
    market.quote(300, Instant.now());
    book =
        new ShadowBook(
            memory,
            book.plans(),
            TestSettings.stock(),
            book.portfolios(),
            null,
            market.market,
            book.risk(),
            book.paper(),
            true);
    book.portfolios().init(book.portfolio(), 100000, Mode.MULTI_AGENT);
    agents =
        new Agents(
            memory,
            agents.catalog(),
            agents.queue(),
            agents.settings(),
            budgets,
            agents.tools(),
            market.market);
    agents.observe(book.snapshot("REGIME_CHANGED"));
    evidence();
    market.quote(300, Instant.now());
    int hour = Instant.now().atZone(ZoneId.of("Europe/Moscow")).getHour();
    assertFalse(memory.hasWindow(hour));
    evidence(1);
    assertEquals("RESEARCH_ONLY", db.queryForObject(
        "select admission from strategy_versions where strategy_id='BREAKOUT' and version=?",
        String.class, shorted ? 2 : 1));
    assertTrue(memory.hasWindow(hour));
    market.quote(300, Instant.now());
    book.propose(book.snapshot("PLAN"), agents);
    var live = book.plans().live().orElseThrow();
    assertEquals(State.ACTIVE, live.state());
    prompts.clear();
    var at = Instant.now();
    market.quote(300, at);
    assertNotNull(live.plan().decision());
    db.update("update strategy_versions set admission='BLOCKED' where strategy_id='BREAKOUT'");
    db.update("update agent_memory set trust='REJECTED' where role='RESEARCHER'");
    book.tick(live, at);
    assertEquals("EXECUTED", state());
    var account = book.portfolios().load(book.portfolio());
    assertEquals(shorted ? PositionSide.SHORT : PositionSide.LONG, account.positionSide());
    assertEquals(40, account.qty().intValueExact());
    if (planned) {
      close = true;
      market.quote(300, Instant.now());
      agents.observe(book.snapshot("CONTROL"));
      hold = true;
      book.propose(book.snapshot("EXIT_HOLD"), agents);
      assertTrue(book.plans().live().isEmpty());
      assertEquals(40, book.portfolios().load(book.portfolio()).qty().intValueExact());
      hold = false;
      book.propose(book.snapshot("EXIT"), agents);
      var exit = book.plans().live().orElseThrow();
      assertEquals(TradeAction.CLOSE, exit.plan().proposal().action());
      assertTrue(prompts.get(Model.MAX).contains("time_OHLCV"));
      var open = new com.fasterxml.jackson.databind.ObjectMapper()
          .readTree(prompts.get(Model.MAX).split("DATA=", 2)[1]).at("/context/open");
      assertEquals("Пробой уровня", open.required("originalReason").asText());
      assertEquals("NONE", open.required("levelNow").asText());
      var original = live.plan().decision();
      assertEquals(Decision.Level.TARGET, original.levelAt(original.target()));
      assertEquals(Decision.Level.STOP, original.levelAt(original.stop()));
      assertEquals(0, book.paper().breakEvenQuote(account)
          .compareTo(open.required("breakEvenQuote").decimalValue()));
      assertFalse(open.has("expires") || open.has("cancelAt"));
      assertEquals(shorted ? 290 : 310, open.required("target").intValue());
      assertEquals(shorted ? 305 : 295, open.required("stop").intValue());
      assertTrue(open.required("netAtTarget").decimalValue().signum() > 0);
      assertTrue(open.required("netAtStop").decimalValue().signum() < 0);
      var estimate = open.required("netIfClosed").decimalValue();
      var fresh = Instant.now();
      market.quote(300, fresh);
      book.tick(exit, fresh);
      assertEquals("EXECUTED", state());
      assertTrue(book.plans().live().isEmpty());
      var flat = book.portfolios().load(book.portfolio());
      assertEquals(PositionSide.FLAT, flat.positionSide());
      assertTrue(flat.realized().signum() < 0);
      assertEquals(0, estimate.compareTo(flat.realized()));
      assertEquals(2, db.queryForObject(
          "select count(*) from orders o join trades t on t.order_id=o.id where position_plan=?",
          Integer.class, live.plan().id()));
      assertEquals("PLAN", db.queryForObject(
          "select exit_reason from orders where position_plan=? and action='CLOSE'",
          String.class, live.plan().id()));
      return;
    }
    db.update("update settings set running=false,multi_paper=false,generation=generation+1");
    var restarted =
        new ShadowBook(
            memory,
            book.plans(),
            book.settings(),
            book.portfolios(),
            null,
            market.market,
            book.risk(),
            book.paper(),
            false);
    restarted.plans().recover(restarted.paperMode());
    var scheduler = new ShadowScheduler(agents, restarted, null);
    var extreme = Instant.now();
    scheduler.accept(
        new SberMarket.Event(SberMarket.Type.PRICE_UPDATED, extreme, null, shorted ? 270 : 330));
    market.disconnect();
    scheduler.poll();
    assertEquals(40, book.portfolios().load(book.portfolio()).qty().intValueExact());
    market.quote(shorted ? 299 : 301, Instant.now());
    scheduler.poll();
    scheduler.poll();
    var flat = book.portfolios().load(book.portfolio());
    assertEquals(PositionSide.FLAT, flat.positionSide());
    assertEquals(
        0,
        new BigDecimal(shorted ? "25.624002" : "25.576002").compareTo(flat.realized()),
        flat.realized().toString());
    var stored =
        db.queryForObject(
            "select realized from orders where position_plan=? and action='CLOSE'",
            BigDecimal.class,
            live.plan().id());
    var cashFlows =
        db.queryForObject(
            """
        select sum((case when o.side='BUY' then -1 else 1 end)*t.price*t.quantity-t.commission)
        from trades t join orders o on o.id=t.order_id where position_plan=?
        """,
            BigDecimal.class,
            live.plan().id());
    assertEquals(0, cashFlows.compareTo(stored));
    assertEquals(0, flat.realized().compareTo(stored));
    assertEquals(
        0,
        stored
            .setScale(2, java.math.RoundingMode.HALF_UP)
            .compareTo(
                (BigDecimal)
                    memory.performance(Instant.now().plusSeconds(1)).getFirst().get("net")));
    assertEquals(
        List.of(shorted ? "OPEN_SHORT" : "OPEN_LONG", "CLOSE"),
        db.queryForList(
            "select action from orders where position_plan=? order by plan_id nulls last",
            String.class,
            live.plan().id()));
    assertTrue(prompts.isEmpty());
  }

  @Test
  void paperRejectsMissingValidationProfitAndUnofficialHistory() throws Exception {
    db.update("update settings set multi_paper=true");
    for (String source : List.of("TINVEST:SBER", "LOCAL:UNVERIFIED")) {
      var bars = new ArrayList<Candle>();
      for (int i = 0; i < 180; i++) {
        double price = source.equals("TINVEST:SBER") && i < 144 ? 200 : 200 + i;
        bars.add(new Candle(Instant.ofEpochSecond(i * 60L), price, price, price, price, 100));
      }
      quote(300, Instant.now());
      var s = book.researchSnapshot();
      agents.research(s, new Dataset(source, Frame.M1, bars));
      assertTrue(memory.evidence().isEmpty());
      assertEquals("UNREVIEWED", db.queryForObject("""
          select h.review_status from research_hypotheses h join agent_experiments x on x.hypothesis=h.id
          where x.snapshot=? and x.step=4
          """, String.class, s.id()));
    }
  }

  @Test
  void marketRefreshAfterMinuteBoundaryRestoresTheSignal() {
    var feed = new ShadowMarket();
    var t = Instant.parse("2026-04-01T10:00:59Z");
    feed.quote(300, t);
    var next = t.plusSeconds(2);
    assertThrows(IllegalStateException.class, () -> feed.market.view(next));
    feed.quote(300, next);
    var spec = new trader.research.strategy.StrategyRegistry.Spec(
        trader.research.strategy.StrategyRegistry.Id.BREAKOUT, 1, 5);
    assertEquals(Side.BUY, feed.market.signal(Frame.M1, spec, next));
  }

  private String state() {
    return db.queryForObject(
        "select state from shadow_plans order by version desc limit 1", String.class);
  }

  private Map<String, Object> balances() {
    return db.queryForMap(
        """
        select state,(select count(*) from orders) orders,(select count(*) from trades) trades
        from portfolios where id=?
        """,
        book.portfolio());
  }

  @Test
  void proCannotSeeValidationAndHoldoutBeforeChoosingParameters() throws Exception {
    String original = null;
    for (int extra : List.of(0, 100)) {
      var bars = new ArrayList<Candle>();
      for (int i = 0; i < 180; i++) {
        double price = 300 + (i >= 108 ? extra : 0);
        bars.add(new Candle(Instant.ofEpochSecond(i * 60L), price, price, price, price, 100));
      }
      agents.research(book.snapshot("HOURLY"), new Dataset("SYNTHETIC:TEST", Frame.M1, bars));
      String prompt = prompts.get(Model.PRO);
      assertFalse(prompt.contains("snapshot\":"));
      if (original != null) assertEquals(original, prompt);
      original = prompt;
    }
  }

  @Test
  void rejectedResearchDoesNotStoreRawBars() {
    var broken =
        new Agents(
            memory,
            agents.catalog(),
            new GigaChatQueue(
                (m, p) -> {
                  throw new IllegalStateException();
                },
                TestSettings.stock(),
                budgets),
            agents.settings(),
            budgets,
            agents.tools(),
            fixture.market);
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 180; i++)
      bars.add(new Candle(Instant.ofEpochSecond(i * 60L), 300, 300, 300, 300, 100));
    assertThrows(
        java.util.concurrent.CompletionException.class,
        () ->
            broken.research(
                book.snapshot("HOURLY"), new Dataset("SYNTHETIC:FAIL", Frame.M1, bars)));
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from research_datasets where source='SYNTHETIC:FAIL'", Integer.class));
  }

  @Test
  void cycleAfterHold() throws Exception {
    var before = balances();
    agents.observe(book.snapshot("VOLUME_SPIKE"));
    evidence();
    assertEquals(2, prompts.size());
    hold = true;
    book.propose(book.snapshot("PLAN"), agents);
    assertTrue(book.plans().live().isEmpty());
    assertTrue(memory.status().contains("HOLD"));
    agents.analyze(book.snapshot("CHART"));
    high = 302;
    hold = false;
    book.propose(book.snapshot("REVISE"), agents);
    var live = book.plans().live().orElseThrow();
    assertEquals(State.ACTIVE, live.state());
    assertEquals(4, prompts.size());
    assertTrue(prompts.get(Model.MAX).contains("Боковое движение"));
    for (var prompt : prompts.values()) {
      String example = prompt.split("Пример формата:\\n")[1].split("\\n")[0];
      assertTrue(new com.fasterxml.jackson.databind.ObjectMapper().readTree(example).isObject());
      assertFalse(prompt.contains("## Допустимый результат"));
      assertFalse(prompt.contains("## Источники знаний"));
    }
    assertEquals(302, live.plan().decision().high().intValueExact());
    assertEquals(
        6,
        db.queryForObject(
            """
        select count(distinct k) from agent_memory,jsonb_object_keys(skills) k
        where available is not null
        """,
            Integer.class));
    var at = live.activated().plusSeconds(1);
    quote(300, at);
    book.tick(live, at);
    book.tick(live, at);
    var entered = book.plans().live().orElseThrow();
    assertEquals(State.TRIGGERED, entered.state());
    quote(320, at.plusSeconds(5));
    book.tick(entered, at.plusSeconds(5));
    assertEquals("EXECUTED", state());
    var net =
        db.queryForObject(
            "select net from shadow_plans where id=?", BigDecimal.class, live.plan().id());
    assertEquals(0, new BigDecimal("785.12004").compareTo(net), net.toString());
    assertEquals(before, balances());
    assertTrue(book.plans().live().isEmpty());
  }

  @Test
  void researchIndependentAndRestartInvalidates() throws Exception {
    evidence();
    assertEquals(Set.of(Model.PRO), prompts.keySet());
    book.propose(book.snapshot("NO_LITE"), agents);
    assertFalse(prompts.containsKey(Model.ULTRA));
    assertTrue(prompts.containsKey(Model.MAX));
    assertEquals("ACTIVE", state());
    db.update("update settings set generation=generation+1");
    book.plans().recover(book.paperMode());
    assertEquals("INVALIDATED", state());
    assertTrue(memory.observation().isEmpty());
  }

  @Test
  void traderCorrectsInvalidResponseOnce() throws Exception {
    var provider = mock(AiProvider.class);
    when(provider.ask(eq(Model.MAX), anyString())).thenReturn(
        new AiProvider.Reply(50, true, "{"),
        new AiProvider.Reply(100, true, """
            {"action":"OPEN_LONG","frame":"M1","low":299,"high":300,"seconds":180,
             "stop":270,"target":303.01,"cancelAt":290,"reason":"Пробой","extra":true}
            """));
    var cfg = TestSettings.stock();
    var trader = new Agents(memory, beans.catalog(), new GigaChatQueue(provider, cfg, budgets),
        cfg, budgets, beans.tools(), fixture.market);
    book.propose(book.snapshot("PLAN"), trader);
    verify(provider, times(2)).ask(eq(Model.MAX), anyString());
    verify(provider).ask(eq(Model.MAX), contains("Исправь предыдущий ответ"));
    verify(budgets).tokens(1, 50);
    verify(budgets).tokens(1, 100);
    assertEquals(State.ACTIVE, book.plans().live().orElseThrow().state());
  }

  @Test
  void staleAndMalformedTraderFailClosed() throws Exception {
    agents.observe(book.snapshot("CONTROL"));
    evidence();
    malformed = true;
    assertThrows(Exception.class, () -> book.propose(book.snapshot("PLAN"), agents));
    assertTrue(book.plans().live().isEmpty());
    malformed = false;
    fixture.disconnect();
    quote(300, Instant.now());
    var stale = book.snapshot("PLAN");
    fixture.disconnect();
    quote(300, Instant.now());
    assertThrows(Exception.class, () -> book.propose(stale, agents));
    assertTrue(book.plans().live().isEmpty());
  }

  @Test
  void cancellationSurvivesPriceRecoveryBeforeTick() throws Exception {
    agents.observe(book.snapshot("CONTROL"));
    book.propose(book.snapshot("PLAN"), agents);
    var active = book.plans().live().orElseThrow();
    var at = active.activated().plusSeconds(1);
    var low = new Event(Type.PRICE_UPDATED, at, null, 296);
    quote(300, at.plusSeconds(1));
    book.tick(active, at.plusSeconds(1), new ShadowBook.Extremes(low, low));
    assertEquals("INVALIDATED", state());
    assertTrue(book.plans().live().isEmpty());
  }

  @Test
  void restoresTriggeredShadowAndCapturesShortLivedLow() throws Exception {
    var before = balances();
    agents.observe(book.snapshot("CONTROL"));
    evidence();
    book.propose(book.snapshot("PLAN"), agents);
    var active = book.plans().live().orElseThrow();
    var at = active.activated().plusMillis(100);
    quote(300, at);
    book.tick(active, at);
    db.update("update settings set generation=generation+1");
    book.plans().recover(book.paperMode());
    var open = book.plans().live().orElseThrow();
    assertEquals(State.TRIGGERED, open.state());
    var low = new Event(Type.PRICE_UPDATED, at.plusSeconds(1), null, 280);
    quote(301, at.plusSeconds(2));
    book.tick(open, at.plusSeconds(2), new ShadowBook.Extremes(low, low));
    assertEquals("EXECUTED", state());
    assertEquals(
        "Стоп-лосс",
        db.queryForObject(
            "select reason from shadow_plans where id=?", String.class, open.plan().id()));
    assertEquals(before, balances());
  }

  @Test
  void resumesOnlyMissingProStepWithoutNewModelCall() throws Exception {
    evidence();
    prompts.clear();
    db.update("delete from agent_experiments where step=4");
    db.update("update settings set generation=generation+1");
    assertTrue(agents.resumeResearch());
    assertFalse(agents.resumeResearch());
    assertTrue(prompts.isEmpty());
  }

  @Test
  void noTradeAndStoppedEngineNeverEnter() throws Exception {
    hold = true;
    book.propose(book.snapshot("CONTROL"), agents);
    assertEquals(0, db.queryForObject("select count(*) from shadow_plans", Integer.class));
    assertEquals("HOLD", db.queryForObject(
        "select result->>'action' from agent_memory where role='TRADER'", String.class));
    assertTrue(book.plans().live().isEmpty());
    assertEquals(Set.of(Model.MAX), prompts.keySet());
    hold = false;
    book.propose(book.snapshot("PLAN"), agents);
    assertEquals("ACTIVE", state());
    db.update("update settings set running=false,generation=generation+1");
    book.plans().recover(book.paperMode());
    assertEquals("INVALIDATED", state());
    assertTrue(book.plans().live().isEmpty());
  }

  @Test
  void seventhValidatedDatasetDoesNotHideFirstPair() throws Exception {
    for (int day = 0; day < 7; day++) evidence(day);
    assertEquals(7, memory.evidence().size());
  }

  @Test
  void databaseLocksApprovalToImmutableVersion() throws Exception {
    agents.observe(book.snapshot("CONTROL"));
    evidence();
    book.propose(book.snapshot("PLAN"), agents);
    var live = book.plans().live().orElseThrow();
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> db.update("update shadow_plans set plan='{}' where id=?", live.plan().id()));
  }

  @Test
  void stoppedJobsCannotReserveAndRoleIsAudited() {
    var s = book.snapshot("CONTROL");
    memory.begin(s, AgentRole.OBSERVER, Model.LITE, List.of(), Instant.now().plusSeconds(60));
    var decisions = beans.decisions();
    long key =
        decisions
            .reserve(
                book.portfolio(),
                Model.LITE.id,
                Mode.MULTI_AGENT,
                Purpose.TRADING,
                10000,
                5000,
                s.id())
            .orElseThrow();
    assertEquals(
        "OBSERVER",
        db.queryForObject("select agent_role from decisions where id=?", String.class, key));
    decisions.recordFailure(key, "INVALID_FIELDS", """
        {"action":"HOLD","low":-1,"reason":"SECRET_MARKER","SECRET_MARKER":{"high":123456}}
        """);
    var excerpt = db.queryForObject("select response_excerpt from model_failures where decision_id=?",
        String.class, key);
    assertTrue(excerpt.contains("HOLD") && excerpt.contains("-1"));
    assertFalse(excerpt.contains("SECRET_MARKER") || excerpt.contains("123456"));
    db.update("update model_failures set created_at=now()-interval '8 days' where decision_id=?", key);
    decisions.purgeFailures();
    assertEquals(0, db.queryForObject("select count(*) from model_failures where decision_id=?",
        Integer.class, key));
    db.update("update settings set generation=generation+1");
    assertTrue(
        decisions
            .reserve(
                book.portfolio(),
                Model.LITE.id,
                Mode.MULTI_AGENT,
                Purpose.TRADING,
                10000,
                5000,
                s.id())
            .isEmpty());
  }

  @Test
  void exhaustedBudgetIsVisible() {
    when(budgets.reserve(
            anyString(), anyString(), any(), any(), anyLong(), anyInt(), any()))
        .thenReturn(OptionalLong.empty());
    assertThrows(Exception.class, () -> agents.observe(book.snapshot("CONTROL")));
    assertTrue(prompts.isEmpty());
    assertTrue(memory.status().contains("BUDGET"));
  }
}
