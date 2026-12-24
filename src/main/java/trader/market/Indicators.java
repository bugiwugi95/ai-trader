package trader.market;

import java.util.List;
import trader.config.Options;
import trader.config.Options.Side;

public record Indicators(
    double price, double rsi, double fast, double slow, double macd, double signal, Side side) {
  private static double ema(double previous, double value, int period) {
    return previous + 2 * (value - previous) / (period + 1);
  }

  public static Indicators of(List<Double> prices, Options c) {
    if (prices.size() < Math.max(c.rsi() + 1, c.slow() + c.signal()))
      throw new IllegalArgumentException();
    double f = prices.getFirst(), s = f, line = 0, gain = 0, loss = 0;
    for (int i = 0; i < prices.size(); i++) {
      double p = prices.get(i);
      if (!(p > 0 && Double.isFinite(p))) throw new IllegalArgumentException();
      f = ema(f, p, c.fast());
      s = ema(s, p, c.slow());
      line = ema(line, f - s, c.signal());
      if (i >= prices.size() - c.rsi()) {
        double change = p - prices.get(i - 1);
        gain += Math.max(0, change);
        loss += Math.max(0, -change);
      }
    }
    double r = gain + loss == 0 ? 50 : 100 * gain / (gain + loss);
    Side side =
        f > s && f - s > line && r < c.upper()
            ? Side.BUY
            : f < s && f - s < line && r > c.lower() ? Side.SELL : Side.HOLD;
    return new Indicators(prices.getLast(), r, f, s, f - s, line, side);
  }
}
