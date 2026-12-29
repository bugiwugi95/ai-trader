package trader.research.service;

import static org.junit.jupiter.api.Assertions.*;
import static trader.research.service.Backtester.*;
import static trader.research.strategy.StrategyRegistry.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import trader.TestSettings;
import trader.config.TradingProperties.PositionSide;
import trader.market.client.SberMarket.Frame;

class BacktesterTest {
  static final Spec BREAK = new Spec(Id.BREAKOUT, 1, 10);
  static final Instant START = Instant.parse("2025-02-04T07:00:00Z");
  final Backtester engine = new Backtester(TestSettings.stock());

  static Candle bar(int i, double open, double high, double low, double close) {
    return new Candle(START.plusSeconds(60L * i), open, high, low, close, 500);
  }

  static Dataset fixture(Candle last) {
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 34; i++) bars.add(bar(i, 300, 300, 300, 300));
    bars.add(bar(34, 300, 301, 300, 301));
    bars.add(last);
    return new Dataset("synthetic-v1", Frame.M1, bars);
  }

  static Dataset series(int size) {
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < size; i++) {
      double open = 300 + 9 * Math.sin(i * 0.19);
      double close = 300 + 9 * Math.sin((i + 1) * 0.19);
      bars.add(bar(i, open, Math.max(open, close) + .1, Math.min(open, close) - .1, close));
    }
    return new Dataset("synthetic-wave", Frame.M1, bars);
  }

  Result run(Dataset data) {
    return engine.run(data, BREAK, new Range(0, data.bars().size(), Phase.FULL), 100000);
  }

  @Test
  void nextOpenUsesWholeLotsAndCostsOnBothLegs() {
    var data = fixture(bar(35, 302, 304, 302, 304));
    var result = run(data);
    assertEquals(result, run(data));
    var trade = result.trades().getFirst();
    assertEquals(START.plusSeconds(35 * 60), trade.entered());
    assertEquals(302.302, trade.entry().doubleValue(), 1e-9);
    assertEquals(303.696, trade.exit().doubleValue(), 1e-9);
    assertEquals(40, trade.quantity());
    var m = result.metrics();
    assertEquals(24.23992, m.fees().doubleValue(), 1e-8);
    assertEquals(24.24, m.slippage().doubleValue(), 1e-8);
    assertEquals(31.52008, m.profit().doubleValue(), 1e-8);
    assertEquals(.03152008, m.returnPct().doubleValue(), 1e-9);
    assertEquals(100, m.winPct().intValue());
    assertNull(m.profitFactor());
    assertEquals(0, trade.net().compareTo(m.averageWin()));
    assertEquals(0, engine.run(data, BREAK, result.range(), 1000).metrics().trades());
    assertEquals(1, ResearchTools.analyzeTradingWindows(result).get(10).trades());
  }

  @Test
  void intrabarPeakBeforeTroughWithoutTarget() {
    var result = run(fixture(bar(35, 302, 310, 297, 305)));
    double peak = 100000 + (310 - 302.302) * 40 - 302.302 * 40 * .001;
    assertEquals(100 * 40 * (310 - 297) / peak, result.metrics().drawdownPct().doubleValue(), 1e-6);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void gapThroughStopUsesWorseOpenWithSlippage(boolean shorted) {
    var bars = new ArrayList<>(fixture(bar(35, 300, 301, 299, 300)).bars());
    if (shorted) bars.set(34, bar(34, 300, 300, 299, 299));
    double gap = shorted ? 330 : 270;
    bars.add(bar(36, gap, gap, gap, gap));
    var result =
        engine.run(
            new Dataset("SYNTHETIC", Frame.M1, bars),
            new Spec(Id.BREAKOUT, shorted ? 2 : 1, 10),
            new Range(0, 37, Phase.FULL),
            100000);
    var trade = result.trades().getFirst();
    assertEquals(gap * (shorted ? 1.001 : .999), trade.exit().doubleValue(), 1e-8);
    assertTrue(trade.net().signum() < 0);
    assertEquals(0, trade.net().compareTo(result.metrics().profit()));
  }

  @Test
  void sameSignalDespiteFutureCrashAndStopBeforeTarget() {
    var crash = fixture(bar(35, 302, 340, 250, 330));
    var trade = run(crash).trades().getFirst();
    assertEquals("STOP", trade.reason());
    assertTrue(trade.net().signum() < 0);
    assertTrue(run(crash).metrics().drawdownPct().signum() > 0);
    assertEquals(0, run(crash).metrics().profitFactor().signum());
    var longer = new ArrayList<>(crash.bars());
    longer.add(bar(36, 200, 220, 100, 120));
    assertEquals(trade, run(new Dataset("suffix", Frame.M1, longer)).trades().getFirst());
    assertEquals(
        trade.entry(), run(fixture(bar(35, 302, 304, 302, 304))).trades().getFirst().entry());
    assertTrue(run(fixture(bar(36, 302, 304, 302, 304))).trades().isEmpty());
  }

  @Test
  void rejectsMalformedInputsAndUnapprovedPositions() {
    assertThrows(IllegalArgumentException.class, () -> new Spec(Id.BREAKOUT, 1, 61));
    assertThrows(IllegalArgumentException.class, () -> new Spec(Id.BREAKOUT, 3, 10));
    assertThrows(IllegalArgumentException.class, () -> series(MAX_BARS + 1));
    assertThrows(IllegalArgumentException.class, () -> bar(0, 300, 200, 100, 150));
    var c = bar(0, 300, 310, 280, 300);
    assertThrows(IllegalArgumentException.class, () -> new Dataset("bad", Frame.M1, List.of(c, c)));
    for (var definition : VERSIONS) {
      var regime = definition.regimes().iterator().next();
      assertFalse(definition.eligible(Frame.M1, regime, PositionSide.SHORT));
      assertFalse(definition.eligible(Frame.M1, regime, PositionSide.LONG));
    }
    assertTrue(definition(Id.NO_TRADE, 1).eligible(Frame.M1, Regime.UNKNOWN, PositionSide.FLAT));
  }

  @Test
  void shortUsesPreviousLowsAndAdverseBoundaryFirst() {
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 34; i++) bars.add(bar(i, 300, 300, 300, 300));
    bars.add(bar(34, 300, 300, 299, 299));
    bars.add(bar(35, 298, 350, 240, 290));
    var result =
        engine.run(
            new Dataset("SYNTHETIC", Frame.M1, bars),
            new Spec(Id.BREAKOUT, 2, 10),
            new Range(0, 36, Phase.FULL),
            100000);
    assertEquals(1, result.trades().size());
    var trade = result.trades().getFirst();
    assertEquals("STOP", trade.reason());
    assertEquals(bars.get(35).start(), trade.entered());
    assertTrue(trade.net().signum() < 0);
    assertEquals(0, trade.net().compareTo(result.metrics().profit()));
    assertTrue(trade.fees().signum() > 0 && trade.slippage().signum() > 0);
  }

  @Test
  void boundedLongRunAndMixedMetrics() {
    var data = series(MAX_BARS);
    var result = run(data);
    var m = result.metrics();
    assertTrue(m.trades() > 10);
    assertEquals(
        0,
        m.profit()
            .compareTo(
                result.trades().stream().map(Trade::net).reduce(BigDecimal.ZERO, BigDecimal::add)));
    var noTrade = engine.run(data, new Spec(Id.NO_TRADE, 1, 0), result.range(), 100000);
    assertEquals(0, noTrade.metrics().profit().signum());
    assertTrue(noTrade.trades().isEmpty());
  }

  @Test
  void exampleReportIncludesLossesAndProfitFactor() {
    var data = series(240);
    var range = new Range(0, 240, Phase.FULL);
    var returns =
        Map.of(
            Id.NO_TRADE,
            0d,
            Id.TREND_FOLLOWING,
            -2339.013721d,
            Id.MEAN_REVERSION,
            -402.186015d,
            Id.BREAKOUT,
            28.390936d);
    for (var d : VERSIONS) {
      if (d.version() != 1) continue;
      var result = engine.run(data, new Spec(d.id(), d.version(), d.defaultValue()), range, 100000);
      var m = ResearchTools.analyzeTradePerformance(result);
      assertEquals(returns.get(d.id()), m.profit().doubleValue(), 1e-5);
      if (d.id() == Id.BREAKOUT) {
        assertEquals(1.235285, m.profitFactor().doubleValue(), 1e-6);
        assertEquals(28.571429, m.winPct().doubleValue(), 1e-6);
        assertEquals(74.528482, m.averageWin().doubleValue(), 1e-6);
        assertEquals(-24.133206, m.averageLoss().doubleValue(), 1e-6);
        assertEquals(.293762, m.drawdownPct().doubleValue(), 1e-6);
      }
    }
  }
}
