package trader;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import trader.broker.service.PaperTradingService;
import trader.config.TradingProperties.*;
import trader.portfolio.model.Portfolio;
import trader.risk.service.RiskService;

class PaperFinanceTest {
  final PaperTradingService paper = new PaperTradingService(TestSettings.stock());
  final RiskService risk = new RiskService(TestSettings.stock());
  final Portfolio p = new Portfolio(100000);

  private void mark(int price) {
    p.update(price, LocalDate.of(2026, 1, 1));
  }

  private void money(String expected, BigDecimal actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(actual), actual.toString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void entryNetChangesSignAtExactRoundTripCost(boolean shorted) {
    var quote = new BigDecimal(shorted ? "1.002001" : "0.998001");
    var target = new BigDecimal(shorted ? "0.998001" : "1.002001");
    var tick = new BigDecimal(shorted ? "-0.000000001" : "0.000000001");
    var estimate = paper.estimateEntry(shorted, quote, target);
    money("0", estimate.net());
    money("0.004", estimate.fees().add(estimate.slippage()));
    assertEquals(1, paper.estimateEntry(shorted, quote, target.add(tick)).net().signum());
    assertEquals(-1, paper.estimateEntry(shorted, quote, target.subtract(tick)).net().signum());
  }

  @Test
  void coveredShortCannotReinvestOrReverse() {
    mark(300);
    assertThrows(
        IllegalStateException.class,
        () -> p.apply(TradeAction.OPEN_SHORT, paper.execute(Side.SELL, 340, p.mark())));
    p.apply(TradeAction.OPEN_SHORT, paper.execute(Side.SELL, 40, p.mark()));
    money("12000", p.collateral());
    money("88000", p.cash());
    money("12000", p.liability());
    money("-23.988", p.unrealized());
    money("0", p.realized());
    assertEquals(0, risk.size(p, Market.STOCK, Side.BUY));
    assertThrows(
        IllegalStateException.class,
        () -> p.apply(TradeAction.OPEN_LONG, paper.execute(Side.BUY, 10, p.mark())));
    mark(280);
    assertEquals("Фиксация прибыли", risk.limit(p));
    mark(320);
    assertEquals("Стоп-лосс", risk.limit(p));
    p.apply(TradeAction.CLOSE, paper.execute(Side.BUY, 40, p.mark()));
    money("-849.6008", p.realized());
    money("0", p.liability());
    money("0", p.collateral());
    money("99150.3992", p.cash());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void closingEstimateIncludesBothFillsAndFindsFirstNonLosingTick(boolean shorted) {
    mark(300);
    Side exit = shorted ? Side.BUY : Side.SELL;
    p.apply(shorted ? TradeAction.OPEN_SHORT : TradeAction.OPEN_LONG,
        paper.execute(shorted ? Side.SELL : Side.BUY, 40, p.mark()));
    money("-48", paper.netIfClosed(p, p.mark()));
    var threshold = paper.breakEvenQuote(p);
    money(shorted ? "298.80" : "301.21", threshold);
    assertTrue(paper.netIfClosed(p, threshold).signum() >= 0);
    var worse = threshold.add(new BigDecimal(shorted ? "0.01" : "-0.01"));
    assertTrue(paper.netIfClosed(p, worse).signum() < 0);
    mark(shorted ? 290 : 310);
    var estimate = paper.netIfClosed(p, p.mark());
    assertTrue(estimate.signum() > 0);
    p.apply(TradeAction.CLOSE, paper.execute(exit, 40, p.mark()));
    assertEquals(0, estimate.compareTo(p.realized()));
  }

  @Test
  void gapLossCannotBeHiddenOrFinanced() {
    mark(300);
    p.apply(TradeAction.OPEN_SHORT, paper.execute(Side.SELL, 40, p.mark()));
    mark(4000);
    p.apply(TradeAction.CLOSE, paper.execute(Side.BUY, 40, p.mark()));
    assertTrue(p.equity().signum() < 0);
    assertEquals(0, risk.size(p, Market.STOCK, Side.BUY));
  }
}
