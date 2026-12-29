package trader;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import trader.broker.service.PaperTradingService;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket.Frame;
import trader.portfolio.model.Portfolio;
import trader.research.service.Backtester;
import trader.research.service.Backtester.*;
import trader.research.strategy.StrategyRegistry.*;
import trader.risk.service.RiskService;

class PaperLoad {
  @Test
  void boundedSyntheticLoad() {
    var start = System.nanoTime();
    var cfg = TestSettings.stock();
    var paper = new PaperTradingService(cfg);
    var risk = new RiskService(cfg);
    var day = LocalDate.of(2026, 1, 1);
    for (int i = 0; i < 100000; i++) {
      var p = new Portfolio(100000);
      boolean shorted = (i & 1) == 1;
      p.update(300, day);
      double qty = risk.size(p, Market.STOCK, Side.BUY);
      p.apply(
          shorted ? TradeAction.OPEN_SHORT : TradeAction.OPEN_LONG,
          paper.execute(shorted ? Side.SELL : Side.BUY, qty, p.mark()));
      p.update(shorted ? 280 : 320, day);
      assertFalse(risk.limit(p).isEmpty());
      p.apply(TradeAction.CLOSE, paper.execute(shorted ? Side.BUY : Side.SELL, qty, p.mark()));
      assertTrue(p.realized().signum() > 0);
    }
    var bars = new ArrayList<Candle>();
    for (int i = 0; i < 5000; i++) {
      double close = 300 + 9 * Math.sin(i * .19);
      bars.add(
          new Candle(Instant.ofEpochSecond(60L * i), close, close + .1, close - .1, close, 100));
    }
    var data = new Dataset("SYNTHETIC", Frame.M1, bars);
    var engine = new Backtester(cfg);
    int trades = 0;
    for (int v = 1; v <= 2; v++)
      for (int n = 5; n < 13; n++)
        trades +=
            engine
                .run(data, new Spec(Id.BREAKOUT, v, n), new Range(0, 5000, Phase.FULL), 100000)
                .trades()
                .size();
    System.out.printf(
        "round_trips=100000 backtests=16 candles=5000 trades=%d elapsed_ms=%d%n",
        trades, (System.nanoTime() - start) / 1000000);
    assertTrue(trades > 0);
  }
}
