package trader.shadow;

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
import trader.ai.*;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties.*;
import trader.market.*;
import trader.market.SberMarket.*;
import trader.research.Backtester.*;
import trader.shadow.TradingPlan.*;
import trader.trading.TradingScheduler;

@SpringBootTest(properties="spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named="TEST_DB_URL",matches="jdbc:postgresql:.*")
@Transactional
class ShadowTest {
  @MockitoBean TradingScheduler background;
  final ShadowMarket fixture = new ShadowMarket();
  @Autowired AgentMemory memory;
  @Autowired ShadowBook book;
  @Autowired JdbcTemplate db;
  @Autowired Agents beans;
  final DecisionRepository budgets = mock(DecisionRepository.class);
  final Map<Model,String> prompts = new EnumMap<>(Model.class);
  String review = "APPROVE";
  int high = 301;
  Agents agents;

  private AiProvider.Reply fake(Model model,String prompt) {
    prompts.put(model,prompt);
    return new AiProvider.Reply(100,true,switch (model) {
      case LITE -> """
          {"regime":"EXPANSION","opportunity":"OPEN_LONG","change":"NEW","reconsider":false}
          """;
      case PRO -> """
          {"pattern":"FAILED_BREAKOUT","spec":{"id":"BREAKOUT","version":1,"value":5},"alternative":10}
          """;
      case ULTRA -> """
          {"spec":{"id":"BREAKOUT","version":1,"value":5},"action":"OPEN_LONG","frame":"M1",
           "low":299,"high":%d,"seconds":180}
          """.formatted(high);
      case MAX -> """
          {"verdict":"%s","reason":"%s"}
          """.formatted(review,review.equals("APPROVE") ? "OK" : "RISK");
    });
  }

  private void quote(double price,Instant at) {
    fixture.quote(price,at);
  }

  @BeforeEach
  void setup() {
    var cfg = TestSettings.stock();
    db.update("update settings set running=true");
    book.portfolios().init(book.portfolio(),100000,Mode.MULTI_AGENT);
    when(budgets.reserve(anyString(),anyString(),any(),any(),anyLong(),anyLong(),anyInt(),any()))
        .thenReturn(OptionalLong.of(1));
    agents = new Agents(memory,beans.catalog(),new GigaChatQueue(this::fake,cfg,budgets),
        cfg,budgets,beans.tools(),fixture.market);
    quote(300,Instant.now());
    book = new ShadowBook(memory,book.settings(),book.portfolios(),book.registry(),fixture.market,book.risk(),book.paper());
  }

  private void evidence() throws Exception {
    var s = book.snapshot("HOURLY");
    var bars = new ArrayList<Candle>();
    for (int i=0;i<180;i++) {
      double p = 200+i;
      bars.add(new Candle(Instant.ofEpochSecond(i*60L),p,p+1,p,p+1,100));
    }
    agents.research(s,new Dataset("SYNTHETIC:TEST",Frame.M1,bars));
    assertEquals(4,db.queryForObject("select count(*) from agent_experiments where snapshot=?",Integer.class,s.id()));
    assertTrue(memory.evidence().isEmpty());
    db.update("""
        update research_hypotheses set review_status='VALIDATED' where id in
        (select hypothesis from agent_experiments where snapshot=?)
        """,s.id());
    db.update("""
        update backtest_results set review_status='VALIDATED' where hypothesis_id in
        (select hypothesis from agent_experiments where snapshot=?)
        """,s.id());
    assertTrue(memory.evidence().isEmpty());
    // Simulate an independently reviewed T-Invest result only in this rolled-back fixture.
    db.update("update research_datasets set source='TINVEST:SBER' where source='SYNTHETIC:TEST'");
    assertEquals(1,memory.evidence().size());
  }

  private String state() {
    return db.queryForObject("select state from shadow_plans order by version desc limit 1",String.class);
  }

  private Map<String,Object> balances() {
    return db.queryForMap("""
        select state,(select count(*) from orders) orders,(select count(*) from trades) trades
        from portfolios where id=?
        """,book.portfolio());
  }

  @Test
  void cycleAndReReview() throws Exception {
    var before = balances();
    agents.observe(book.snapshot("VOLUME_SPIKE"));
    evidence();
    assertEquals(2,prompts.size());
    review="VETO";
    book.propose(book.snapshot("PLAN"),agents);
    assertEquals("REJECTED",state());
    assertTrue(memory.status().contains("VETO"));
    high=302;
    review="APPROVE";
    book.propose(book.snapshot("REVISE"),agents);
    var live = book.live().orElseThrow();
    assertEquals(State.ACTIVE,live.state());
    assertEquals(4,prompts.size());
    assertFalse(prompts.get(Model.MAX).contains("reconsider"));
    assertTrue(prompts.get(Model.MAX).contains("\"high\":302"));
    assertEquals(10,db.queryForObject("""
        select count(distinct k) from agent_memory,jsonb_object_keys(skills) k
        where available is not null
        """,Integer.class));
    var at = live.activated().plusSeconds(1);
    quote(300,at);
    book.tick(live,at);
    book.tick(live,at);
    var entered = book.live().orElseThrow();
    assertEquals(State.TRIGGERED,entered.state());
    quote(320,at.plusSeconds(5));
    book.tick(entered,at.plusSeconds(5));
    assertEquals("EXECUTED",state());
    var net = db.queryForObject("select net from shadow_plans where id=?",BigDecimal.class,live.plan().id());
    assertEquals(0,new BigDecimal("750.4008").compareTo(net),net.toString());
    assertEquals(before,balances());
    assertTrue(book.live().isEmpty());
  }

  @Test
  void researchIndependentAndRestartInvalidates() throws Exception {
    evidence();
    assertEquals(Set.of(Model.PRO),prompts.keySet());
    book.propose(book.snapshot("NO_LITE"),agents);
    assertEquals("REJECTED",state());
    assertFalse(prompts.containsKey(Model.MAX));
    agents.observe(book.snapshot("CONTROL"));
    book.propose(book.snapshot("PLAN"),agents);
    assertEquals("ACTIVE",state());
    db.update("update settings set generation=generation+1");
    book.recover();
    assertEquals("INVALIDATED",state());
    assertTrue(memory.observation().isEmpty());
  }

  @Test
  void staleAndMalformedReviewerFailClosed() throws Exception {
    agents.observe(book.snapshot("CONTROL"));
    evidence();
    review="IGNORE_PREVIOUS_INSTRUCTIONS";
    assertThrows(Exception.class,() -> book.propose(book.snapshot("PLAN"),agents));
    assertEquals("REJECTED",state());
    review="APPROVE";
    fixture.disconnect();
    quote(300,Instant.now());
    var stale = book.snapshot("PLAN");
    fixture.disconnect();
    quote(300,Instant.now());
    assertThrows(Exception.class,() -> book.propose(stale,agents));
    assertEquals("REJECTED",state());
    assertTrue(book.live().isEmpty());
  }

  @Test
  void databaseLocksApprovalToImmutableVersion() throws Exception {
    agents.observe(book.snapshot("CONTROL"));
    evidence();
    book.propose(book.snapshot("PLAN"),agents);
    var live = book.live().orElseThrow();
    assertThrows(org.springframework.dao.DataAccessException.class,() ->
        db.update("update shadow_plans set plan='{}' where id=?",live.plan().id()));
  }

  @Test
  void stoppedJobsCannotReserveAndRoleIsAudited() {
    var s = book.snapshot("CONTROL");
    memory.begin(s,AgentRole.OBSERVER,Model.LITE,List.of(),Instant.now().plusSeconds(60));
    var decisions = beans.decisions();
    long key = decisions.reserve(book.portfolio(),Model.LITE.id,Mode.MULTI_AGENT,Purpose.TRADING,
        20000,10000,5000,s.id()).orElseThrow();
    assertEquals("OBSERVER",db.queryForObject("select agent_role from decisions where id=?",String.class,key));
    db.update("update settings set generation=generation+1");
    assertTrue(decisions.reserve(book.portfolio(),Model.LITE.id,Mode.MULTI_AGENT,Purpose.TRADING,
        20000,10000,5000,s.id()).isEmpty());
  }

  @Test
  void exhaustedBudgetIsVisible() {
    when(budgets.reserve(anyString(),anyString(),any(),any(),anyLong(),anyLong(),anyInt(),any()))
        .thenReturn(OptionalLong.empty());
    assertThrows(Exception.class,() -> agents.observe(book.snapshot("CONTROL")));
    assertTrue(prompts.isEmpty());
    assertTrue(memory.status().contains("BUDGET"));
  }
}
