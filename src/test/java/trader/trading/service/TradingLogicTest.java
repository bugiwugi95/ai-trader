package trader.trading.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import trader.ai.client.AiProvider;
import trader.ai.client.GigaChatClient;
import trader.ai.exception.InvalidDecisionException;
import trader.ai.repository.DecisionRepository;
import trader.ai.service.AiDecisionService;
import trader.ai.service.GigaChatQueue;
import trader.broker.client.Broker;
import trader.broker.service.PaperTradingService;
import trader.config.*;
import trader.config.TradingProperties.*;
import trader.market.client.MarketDataProvider;
import trader.market.client.SberMarket;
import trader.market.model.TechnicalIndicators;
import trader.market.service.MarketDataService;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.PortfolioRepository;
import trader.risk.service.RiskService;
import trader.trading.event.TradingNotifier;
import trader.trading.repository.CycleRepository;
import trader.trading.scheduler.ProtectionScheduler;

class TradingLogicTest {
  final TradingProperties properties =
      new TradingProperties(
          false,
          15,
          Set.of(Market.STOCK),
          Set.of(Mode.ALGO, Mode.SINGLE, Mode.CASCADE),
          false,
          false,
          Mode.ALGO,
          1000,
          Model.PRO,
          2,
          Map.of(Model.LITE, 5000L),
          Map.of(Model.PRO, 5000L),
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
  final RiskService risk = new RiskService(properties);
  final Portfolio portfolio = new Portfolio(100000);
  final ObjectMapper mapper = new ObjectMapper();
  final GigaChatClient giga = mock(GigaChatClient.class);
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final AiDecisionService advisor =
      new AiDecisionService(
          new GigaChatQueue(giga, properties, new DecisionRepository(db)),
          properties,
          new DecisionRepository(db),
          mapper);
  final TechnicalIndicators signal = new TechnicalIndicators(300, 55, 301, 299, 2, 1, Side.BUY);

  final MarketDataService.MarketSnapshot snapshot =
      new MarketDataService.MarketSnapshot(java.time.Instant.now().getEpochSecond() - 901, signal);

  @Test
  void independentDecisionsOnSameFlatMarket() {
    var data = TechnicalIndicators.of(Collections.nCopies(90, 300d), properties);
    var flat =
        new MarketDataService.MarketSnapshot(snapshot.time(), data, false, List.of(299d, 300d));
    assertEquals(Side.HOLD, advisor.assess("a", Mode.ALGO, "SBER", flat, portfolio, 40).side());
    verifyNoInteractions(giga);
    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response(answer(false)));
    when(giga.ask(eq(Model.LITE), anyString()))
        .thenReturn(response(answer(false).replace("BUY", "SELL")));
    assertEquals(Side.BUY, advisor.assess("s", Mode.SINGLE, "SBER", flat, portfolio, 40).side());
    portfolio.apply(Side.BUY, new Portfolio.OrderFill(10, 300, 3));
    assertEquals(Side.SELL, advisor.assess("c", Mode.CASCADE, "SBER", flat, portfolio, 0).side());
    verify(giga)
        .ask(
            eq(Model.PRO),
            argThat(
                prompt ->
                    prompt.contains("[299.0, 300.0]")
                        && prompt.contains("100000.00")
                        && prompt.contains("40.0 шт")
                        && !prompt.contains("side")));
    verify(giga).ask(eq(Model.LITE), contains("позиция 10"));
  }

  @Test
  void legacyBalance() throws Exception {
    var legacy =
        mapper.readValue(
            "{\"cash\":0.3,\"initial\":0.3,\"qty\":0,\"entry\":0,\"mark\":0.1,\"opening\":0.3,\"peak\":0.3,\"candle\":7}",
            Portfolio.class);
    legacy.apply(Side.BUY, new Portfolio.OrderFill(3, 0.1, 0));
    var restored = mapper.readValue(mapper.writeValueAsString(legacy), Portfolio.class);
    assertEquals(7, restored.candle());
    assertEquals(0, restored.cash().signum());
    assertEquals(0, restored.equity().compareTo(new java.math.BigDecimal("0.3")));
  }

  @BeforeEach
  void start() {
    when(db.queryForObject(anyString(), eq(Boolean.class), any(UUID.class))).thenReturn(true);
    when(db.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
    when(db.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
    when(db.update(
            eq(
                "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null"),
            anyInt(),
            anyLong()))
        .thenReturn(1);
    portfolio.update(300, LocalDate.now());
  }

  @Test
  void flat() {
    var d = TechnicalIndicators.of(Collections.nCopies(90, 250d), properties);
    assertEquals(50, d.rsi());
    assertEquals(250, d.fast());
    assertEquals(0, d.macd());
    assertEquals(Side.HOLD, d.side());
  }

  @Test
  void momentum() {
    var p = new ArrayList<>(Collections.nCopies(60, 100d));
    for (int i = 0; i < 14; i++) p.add(100 + i * .1 + (i % 2));
    assertEquals(Side.BUY, TechnicalIndicators.of(p, properties).side());
    assertEquals(
        Side.SELL,
        TechnicalIndicators.of(p.stream().map(x -> 200 - x).toList(), properties).side());
    p.add(Double.NaN);
    assertThrows(IllegalArgumentException.class, () -> TechnicalIndicators.of(p, properties));
  }

  @Test
  void lotAndCosts() {
    var broker = new PaperTradingService(properties);
    double q = risk.size(portfolio, Market.STOCK, Side.BUY);
    assertEquals(40, q);
    portfolio.apply(Side.BUY, broker.execute(Side.BUY, q, java.math.BigDecimal.valueOf(300)));
    assertEquals(100000 - 12000 * 1.001 * 1.001, portfolio.cash().doubleValue(), 1e-6);
    assertEquals(0, risk.size(portfolio, Market.STOCK, Side.BUY));
    portfolio.apply(Side.SELL, broker.execute(Side.SELL, q, java.math.BigDecimal.valueOf(310)));
    assertEquals(
        100000 - 12000 * 1.001 * 1.001 + 12400 * .999 * .999,
        portfolio.equity().doubleValue(),
        1e-6);
    assertEquals(0, portfolio.qty().doubleValue());
  }

  @Test
  void noShortOrCredit() {
    assertThrows(
        IllegalStateException.class,
        () -> portfolio.apply(Side.SELL, new Portfolio.OrderFill(1, 10, 0)));
    assertThrows(
        IllegalStateException.class,
        () -> portfolio.apply(Side.BUY, new Portfolio.OrderFill(1000, 100, 1)));
    assertEquals(100000, portfolio.cash().doubleValue());
  }

  @Test
  void stops() throws Exception {
    portfolio.apply(Side.BUY, new Portfolio.OrderFill(10, 300, 0));
    mapper.updateValue(portfolio, Map.of("mark", 290));
    assertEquals("Стоп-лосс", risk.limit(portfolio));
    mapper.updateValue(portfolio, Map.of("mark", 320));
    assertEquals("Фиксация прибыли", risk.limit(portfolio));
    mapper.updateValue(portfolio, Map.of("opening", 106000));
    assertEquals("Дневной убыток", risk.limit(portfolio));
    mapper.updateValue(portfolio, Map.of("peak", 120000));
    assertEquals("Максимальная просадка", risk.limit(portfolio));
    assertEquals(10, risk.size(portfolio, Market.STOCK, Side.SELL));
  }

  @Test
  void freezeNewEntries() throws Exception {
    mapper.updateValue(portfolio, Map.of("cash", 96000));
    assertEquals(0, risk.size(portfolio, Market.STOCK, Side.BUY));
    portfolio.update(300, LocalDate.now().plusDays(1));
    assertTrue(risk.size(portfolio, Market.STOCK, Side.BUY) > 0);
    mapper.updateValue(portfolio, Map.of("peak", 110000));
    assertEquals(0, risk.size(portfolio, Market.STOCK, Side.BUY));
  }

  String answer(boolean review) {
    return """
    {"action":"BUY","instrument":"SBER","reason":"Рост","confidence":0.9,"review":%s}
    """
        .formatted(review);
  }

  AiProvider.Reply response(String text) {
    return new AiProvider.Reply(145, true, text);
  }

  @Test
  void confidentHoldOverridesBuyWithoutEscalation() {
    when(giga.ask(eq(Model.LITE), anyString()))
        .thenReturn(response(answer(false).replace("BUY", "HOLD")));
    var decision = advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40);
    assertEquals(Side.HOLD, decision.side());
    verify(giga, times(1)).ask(any(), anyString());
  }

  @Test
  void escalation() {
    when(giga.ask(eq(Model.LITE), anyString())).thenReturn(response(answer(true)));
    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response(answer(false)));
    assertEquals(
        Side.BUY, advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40).side());
    verify(db, times(2))
        .update(
            "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
            145,
            0L);
    verify(giga, times(2)).ask(any(), anyString());
  }

  @Test
  void ambiguous() {
    when(giga.ask(any(), anyString())).thenReturn(response(answer(true)));
    assertEquals(
        Side.HOLD, advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40).side());
    verify(giga, times(2)).ask(any(), anyString());
  }

  @Test
  void failedApi() {
    when(giga.ask(any(), anyString())).thenThrow(new IllegalStateException());
    assertThrows(
        IllegalStateException.class,
        () -> advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40).side());
    verify(giga).ask(eq(Model.LITE), anyString());
  }

  @Test
  void invalidStillCounted() {
    when(giga.ask(any(), anyString())).thenReturn(response("error"));
    assertThrows(
        IllegalArgumentException.class,
        () -> advisor.assess("x", Mode.SINGLE, "SBER", snapshot, portfolio, 40).side());
    verify(db, times(2))
        .update(
            "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
            145,
            0L);
  }

  @Test
  void strategyBudgetBoundary() {
    when(db.queryForObject(anyString(), eq(Long.class), eq(Model.PRO.id)))
        .thenReturn(3464L, 3465L);
    when(giga.ask(any(), anyString())).thenReturn(response(answer(false)));
    assertEquals(
        Side.BUY, advisor.assess("x", Mode.SINGLE, "SBER", snapshot, portfolio, 40).side());
    assertThrows(
        AiDecisionService.TokenLimitException.class,
        () -> advisor.assess("x", Mode.SINGLE, "SBER", snapshot, portfolio, 40));
    verify(giga).ask(any(), anyString());
  }

  @Test
  void exhausted() {
    when(db.queryForObject(anyString(), eq(Long.class), eq(Model.LITE.id))).thenReturn(5000L);
    assertThrows(
        IllegalStateException.class,
        () -> advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40).side());
    verifyNoInteractions(giga);
  }

  @Test
  void liveInputsWithVirtualExecution() {
    assertFalse(properties.demo());
    for (Market market : Market.values())
      for (Mode mode : Mode.values()) assertFalse(properties.external(market, mode));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = Side.class,
      names = {"HOLD", "BUY"})
  void independentBuyUsesOnlyPaperOrders(Side algo) {
    var provider = mock(MarketDataProvider.class);
    when(provider.market()).thenReturn(Market.STOCK);
    when(provider.quote()).thenReturn(new MarketDataProvider.Quote(105, java.time.Instant.now()));
    var prices = new TreeMap<Long, Double>();
    long start = java.time.Instant.now().getEpochSecond() - 74 * 900;
    for (int i = 0; i < 74; i++) prices.put(start + i * 900, 100d);
    if (algo == Side.BUY)
      for (int i = 0; i < 14; i++) prices.put(start + (60 + i) * 900, 100 + i * .1 + (i % 2));
    when(provider.candles(any())).thenReturn(prices);
    var feed = new MarketDataService(List.of(provider), properties);
    var snapshot = feed.read(Market.STOCK);
    assertEquals(algo, snapshot.data().side());
    assertEquals(8, snapshot.closes().size());
    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response(answer(false)));
    var portfolios = mock(PortfolioRepository.class);
    when(portfolios.running()).thenReturn(true);
    when(portfolios.ownsEngine()).thenReturn(true);
    when(portfolios.load("x")).thenReturn(portfolio);
    when(portfolios.reserve(eq("x"), eq(portfolio), any(), eq(false))).thenReturn(true);
    var broker = mock(Broker.class);
    var orders =
        new OrderService(
            properties,
            portfolios,
            mock(TradingNotifier.class),
            List.of(broker),
            new PaperTradingService(properties));
    var engine =
        new TradingEngine(
            properties,
            portfolios,
            risk,
            feed,
            orders,
            advisor,
            mock(CycleRepository.class),
            event -> {});
    var result = engine.step("x", Market.STOCK, Mode.SINGLE, snapshot);
    assertEquals(Side.BUY, result.decision());
    assertEquals(105, portfolio.mark().doubleValue());
    assertEquals(snapshot.data().price(), result.indicators().price());
    verify(giga).ask(eq(Model.PRO), anyString());
    verify(portfolios).settlePaper(eq("x"), eq(portfolio), any(), any());
    verifyNoInteractions(broker);

    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response("invalid"));
    var invalid =
        engine.step(
            "x",
            Market.STOCK,
            Mode.SINGLE,
            new MarketDataService.MarketSnapshot(snapshot.time() + 900, snapshot.data()));
    assertTrue(invalid.error());
    assertNull(invalid.decision());
    verify(portfolios, times(1)).reserve(anyString(), any(), any(), anyBoolean());
  }

  @Test
  void fencedLowConfidenceAdvancesToNextModel() {
    when(giga.ask(eq(Model.LITE), anyString()))
        .thenReturn(response("```json\n" + answer(false).replace("0.9", "0.7") + "```"));
    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response(answer(false)));
    assertEquals(
        Side.BUY, advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40).side());
    verify(giga).ask(eq(Model.PRO), anyString());
    verify(db, times(2))
        .update(
            "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
            145,
            0L);
  }

  @Test
  void invalidCascadeBlocksEvenWhenNextModelCouldConfirm() {
    when(giga.ask(any(), anyString())).thenReturn(response(answer(false).replace("SBER", "BTC")));
    assertThrows(
        InvalidDecisionException.class,
        () -> advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40));
    verify(giga, times(2)).ask(eq(Model.LITE), anyString());
    verify(db, times(2))
        .update(
            "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
            145,
            0L);
    verify(db, times(2)).update(eq("update decisions set verdict=? where id=?"), contains("Тикер"), eq(0L));
  }

  @Test
  void incompleteGenerationChargedBeforeRejection() {
    when(giga.ask(any(), anyString())).thenReturn(new AiProvider.Reply(300, false, answer(false)));
    assertThrows(
        InvalidDecisionException.class,
        () -> advisor.assess("x", Mode.SINGLE, "SBER", snapshot, portfolio, 40));
    verify(db, times(2))
        .update(
            "update decisions set tokens=?,accounted_at=clock_timestamp() where id=? and tokens is null",
            300,
            0L);
  }

  @Test
  void budgetCheckedBeforeEscalation() {
    when(db.queryForObject(anyString(), eq(Long.class), eq(Model.PRO.id))).thenReturn(3465L);
    when(giga.ask(any(), anyString())).thenReturn(response(answer(true)));
    assertThrows(
        IllegalStateException.class,
        () -> advisor.assess("x", Mode.CASCADE, "SBER", snapshot, portfolio, 40));
    verify(giga, times(1)).ask(any(), anyString());
  }

  @Test
  void paperSaleReceiptIncludesBothCommissions() {
    var portfolios = mock(PortfolioRepository.class);
    when(portfolios.reserve(anyString(), any(), any(), anyBoolean())).thenReturn(true);
    doAnswer(
            call -> {
              PortfolioRepository.PendingOrder order = call.getArgument(2);
              portfolio.apply(order.side(), call.getArgument(3));
              return null;
            })
        .when(portfolios)
        .settlePaper(anyString(), any(), any(), any());
    var notifier = mock(TradingNotifier.class);
    var orders =
        new OrderService(
            properties, portfolios, notifier, List.of(), new PaperTradingService(properties));
    orders.execute(
        "x",
        portfolio,
        Market.STOCK,
        Mode.ALGO,
        Side.BUY,
        10,
        false,
        "Технический сигнал",
        snapshot,
        java.time.Instant.now().plusSeconds(60));
    portfolio.update(310, LocalDate.now());
    orders.execute(
        "x",
        portfolio,
        Market.STOCK,
        Mode.ALGO,
        Side.SELL,
        10,
        false,
        "Технический сигнал",
        snapshot,
        java.time.Instant.now().plusSeconds(60));
    verify(notifier)
        .orderSettled(
            argThat(
                r ->
                    r.side() == Side.SELL
                        && r.profit().compareTo(portfolio.cash().subtract(portfolio.initial()))
                            == 0));
  }

  @Test
  void protectiveOrdersDoNotWaitForAnalysis() throws Exception {
    var repo = mock(PortfolioRepository.class);
    when(repo.ownsEngine()).thenReturn(true);
    when(repo.running()).thenReturn(true);
    var open = new Portfolio(100000);
    open.update(300, LocalDate.now());
    open.apply(Side.BUY, new Portfolio.OrderFill(10, 300, 3));
    open.recordCandle(1);
    when(repo.load(anyString())).thenAnswer(call -> new Portfolio(100000));
    when(repo.load(properties.id(Market.STOCK, Mode.SINGLE))).thenReturn(open);
    var provider = mock(MarketDataProvider.class);
    when(provider.market()).thenReturn(Market.STOCK);
    var bars = new TreeMap<Long, Double>();
    long end = java.time.Instant.now().getEpochSecond() - 901;
    for (int i = 0; i < 80; i++) bars.put(end - i * 900, 300d);
    when(provider.candles(any())).thenReturn(bars);
    when(provider.quote()).thenReturn(new MarketDataProvider.Quote(270, java.time.Instant.now()));
    var feed = new MarketDataService(List.of(provider), properties);
    var entered = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var slow = mock(AiDecisionService.class);
    when(slow.assess(anyString(), any(), anyString(), any(), any(), anyDouble()))
        .thenAnswer(
            call -> {
              entered.countDown();
              release.await(10, java.util.concurrent.TimeUnit.SECONDS);
              return new AiDecisionService.Assessment(Side.HOLD, "wait");
            });
    var orders =
        new OrderService(
            properties,
            repo,
            mock(TradingNotifier.class),
            List.of(),
            new PaperTradingService(properties));
    var engine =
        new TradingEngine(
            properties, repo, risk, feed, orders, slow, mock(CycleRepository.class), event -> {});
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var analysis = pool.submit(engine::analyze);
      try {
        assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
        pool.submit(engine::protectPositions).get(3, java.util.concurrent.TimeUnit.SECONDS);
        verify(repo)
            .reserve(
                eq(properties.id(Market.STOCK, Mode.SINGLE)),
                eq(open),
                argThat(o -> o.side() == Side.SELL && o.quantity() == 10),
                eq(false));
        assertFalse(analysis.isDone());
      } finally {
        release.countDown();
      }
      analysis.get();
    }
  }

  @Test
  void staleQuoteAndSnapshotCannotTriggerPurchase() {
    var now = java.time.Instant.now();
    assertThrows(
        IllegalStateException.class,
        () -> new MarketDataProvider.Quote(300, now.minusSeconds(61)).expires());
    assertThrows(
        IllegalArgumentException.class, () -> new MarketDataProvider.Quote(Double.NaN, now));
    var repo = mock(PortfolioRepository.class);
    when(repo.load("x")).thenReturn(portfolio);
    var orders =
        new OrderService(
            properties,
            repo,
            mock(TradingNotifier.class),
            List.of(),
            new PaperTradingService(properties));
    var engine =
        new TradingEngine(
            properties,
            repo,
            risk,
            new MarketDataService(List.of(), properties),
            orders,
            advisor,
            mock(CycleRepository.class),
            event -> {});
    var stale =
        new MarketDataService.MarketSnapshot(
            now.getEpochSecond() - 905,
            signal,
            false,
            List.of(300d),
            UUID.randomUUID(),
            now.minusSeconds(121));
    assertTrue(engine.step("x", Market.STOCK, Mode.SINGLE, stale).error());
    verify(repo, never()).reserve(anyString(), any(), any(), anyBoolean());
    verifyNoInteractions(giga);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = Mode.class,
      names = {"ALGO", "SINGLE", "CASCADE"})
  void stoppedPaperRetainsBreachWhileWaitingForQuote(Mode mode) {
    var repo = mock(PortfolioRepository.class);
    when(repo.ownsEngine()).thenReturn(true);
    when(repo.running()).thenReturn(false);
    portfolio.apply(Side.BUY, new Portfolio.OrderFill(10, 300, 3));
    when(repo.load(anyString())).thenAnswer(call -> new Portfolio(100000));
    when(repo.load(properties.id(Market.STOCK, mode))).thenReturn(portfolio);
    var provider = mock(MarketDataProvider.class);
    var now = java.time.Instant.now();
    when(provider.market()).thenReturn(Market.STOCK);
    when(provider.quote())
        .thenThrow(new IllegalStateException())
        .thenReturn(new MarketDataProvider.Quote(301, now));
    var orders =
        new OrderService(
            properties,
            repo,
            mock(TradingNotifier.class),
            List.of(),
            new PaperTradingService(properties));
    var engine =
        new TradingEngine(
            properties,
            repo,
            risk,
            new MarketDataService(List.of(provider), properties),
            orders,
            advisor,
            mock(CycleRepository.class),
            event -> {});
    var protection = new ProtectionScheduler(engine);
    protection.price(
        new SberMarket.Event(SberMarket.Type.PRICE_UPDATED, now.minusSeconds(1), null, 270));
    protection.price(new SberMarket.Event(SberMarket.Type.CONNECTION_LOST, now, null, 0));
    protection.checkUpdates();
    verify(repo, never()).reserve(anyString(), any(), any(), anyBoolean());
    protection.price(new SberMarket.Event(SberMarket.Type.PRICE_UPDATED, now, null, 301));
    protection.checkUpdates();
    verify(repo)
        .reserve(
            eq(properties.id(Market.STOCK, mode)),
            eq(portfolio),
            argThat(o -> o.side() == Side.SELL && o.quantity() == 10),
            eq(true));
    assertEquals(301, portfolio.mark().doubleValue());
    verifyNoInteractions(giga);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(doubles = {270, 330})
  void transientLimitUsesLatestPriceAndOneIntent(double extreme) {
    var repo = mock(PortfolioRepository.class);
    when(repo.ownsEngine()).thenReturn(true);
    when(repo.running()).thenReturn(true);
    portfolio.apply(Side.BUY, new Portfolio.OrderFill(10, 300, 3));
    when(repo.load(anyString())).thenAnswer(call -> new Portfolio(100000));
    when(repo.load(properties.id(Market.STOCK, Mode.SINGLE))).thenReturn(portfolio);
    var provider = mock(MarketDataProvider.class);
    var now = java.time.Instant.now();
    when(provider.market()).thenReturn(Market.STOCK);
    when(provider.quote()).thenReturn(new MarketDataProvider.Quote(301, now));
    var orders =
        new OrderService(
            properties,
            repo,
            mock(TradingNotifier.class),
            List.of(),
            new PaperTradingService(properties));
    var engine =
        new TradingEngine(
            properties,
            repo,
            risk,
            new MarketDataService(List.of(provider), properties),
            orders,
            advisor,
            mock(CycleRepository.class),
            event -> {});
    var protection = new ProtectionScheduler(engine);
    protection.price(
        new SberMarket.Event(SberMarket.Type.PRICE_UPDATED, now.minusMillis(1), null, extreme));
    protection.price(new SberMarket.Event(SberMarket.Type.PRICE_UPDATED, now, null, 301));
    protection.checkUpdates();
    protection.checkUpdates();
    verify(repo)
        .reserve(anyString(), eq(portfolio), argThat(o -> o.side() == Side.SELL), eq(false));
    assertEquals(301, portfolio.mark().doubleValue());
    verifyNoInteractions(giga);
  }
}
