package trader;

import java.util.*;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

public final class TestSettings {
  private TestSettings() {}

  public static TradingProperties stock() {
    var budgets = Map.of(Model.LITE, 5000L, Model.PRO, 5000L, Model.MAX, 5000L, Model.ULTRA, 5000L);
    return new TradingProperties(
        false,
        15,
        Set.of(Market.STOCK),
        Set.of(Mode.SINGLE),
        false,
        false,
        Mode.ALGO,
        1000,
        Model.PRO,
        2,
        null,
        budgets,
        budgets,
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
  }
}
