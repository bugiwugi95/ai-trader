package trader.market.model;

import java.util.List;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Side;

public record TechnicalIndicators(
    double price, double rsi, double fast, double slow, double macd, double signal, Side side) {
  private static double ema(double previous, double value, int period) {
    return previous + 2 * (value - previous) / (period + 1);
  }

  public static TechnicalIndicators of(List<Double> prices, TradingProperties properties) {
    if (prices.size() < Math.max(properties.rsi() + 1, properties.slow() + properties.signal()))
      throw new IllegalArgumentException();
    double f = prices.getFirst(), s = f, line = 0, gain = 0, loss = 0;
    for (int i = 0; i < prices.size(); i++) {
      double p = prices.get(i);
      if (!(p > 0 && Double.isFinite(p))) throw new IllegalArgumentException();
      f = ema(f, p, properties.fast());
      s = ema(s, p, properties.slow());
      line = ema(line, f - s, properties.signal());
      if (i >= prices.size() - properties.rsi()) {
        double change = p - prices.get(i - 1);
        gain += Math.max(0, change);
        loss += Math.max(0, -change);
      }
    }
    double r = gain + loss == 0 ? 50 : 100 * gain / (gain + loss);
    Side side =
        f > s && f - s > line && r < properties.upper()
            ? Side.BUY
            : f < s && f - s < line && r > properties.lower() ? Side.SELL : Side.HOLD;
    return new TechnicalIndicators(prices.getLast(), r, f, s, f - s, line, side);
  }
}
