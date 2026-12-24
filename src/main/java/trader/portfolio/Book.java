package trader.portfolio;

import java.time.LocalDate;
import trader.config.Options.Side;

public class Book {
  public double cash, initial, qty, entry, mark, peak, opening;
  public long candle = -1;
  public LocalDate day;

  public Book() {}

  public Book(double initial) {
    cash = this.initial = peak = opening = initial;
  }

  public double equity() {
    return cash + qty * mark;
  }

  public void update(double price, LocalDate today) {
    if (!today.equals(day)) {
      opening = equity();
      day = today;
    }
    mark = price;
    peak = Math.max(peak, equity());
  }

  public record Fill(double qty, double price, double fee) {}

  public void apply(Side side, Fill fill) {
    double q = fill.qty, p = fill.price, f = fill.fee;
    if (!(q > 0 && p > 0 && f >= 0 && Double.isFinite(q * p + f)))
      throw new IllegalArgumentException();
    if (side == Side.BUY && qty == 0 && cash >= q * p + f) {
      cash -= q * p + f;
      qty = q;
      entry = (q * p + f) / q;
    } else if (side == Side.SELL && q <= qty + 1e-12 && cash + q * p >= f) {
      cash += q * p - f;
      qty -= q;
      if (qty < 1e-12) {
        qty = 0;
        entry = 0;
      }
    } else throw new IllegalStateException();
  }
}
