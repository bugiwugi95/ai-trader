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
