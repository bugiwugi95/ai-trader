package trader.portfolio;

import static java.math.BigDecimal.*;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import java.math.*;
import java.time.LocalDate;
import trader.config.TradingProperties.Side;

@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
public class Portfolio {
  private BigDecimal cash, initial, qty = ZERO, entry = ZERO, mark = ZERO, peak, opening;
  private long candle = -1;
  long openedMillis;

  public long openedMillis() {
    return openedMillis;
  }
  private LocalDate day;
  @com.fasterxml.jackson.annotation.JsonIgnore long revision;
  @com.fasterxml.jackson.annotation.JsonIgnore long generation;

  public trader.config.TradingProperties.PositionSide positionSide() {
    if (qty.signum() < 0) throw new IllegalStateException("SHORT отключён");
    return qty.signum() == 0 ? trader.config.TradingProperties.PositionSide.FLAT
        : trader.config.TradingProperties.PositionSide.LONG;
  }

  public Portfolio() {}

  public Portfolio(double initial) {
    cash = this.initial = peak = opening = valueOf(initial);
  }

  public BigDecimal cash() {
    return cash;
  }

  public BigDecimal initial() {
    return initial;
  }

  public BigDecimal qty() {
    return qty;
  }

  public BigDecimal entry() {
    return entry;
  }

  public BigDecimal mark() {
    return mark;
  }

  public BigDecimal peak() {
    return peak;
  }

  public BigDecimal opening() {
    return opening;
  }

  public long candle() {
    return candle;
  }

  public void recordCandle(long time) {
    candle = time;
  }

  public BigDecimal equity() {
    return cash.add(qty.multiply(mark));
  }

  public BigDecimal change(BigDecimal base) {
    return equity().subtract(base).movePointRight(2).divide(base, MathContext.DECIMAL128);
  }

  public void update(double price, LocalDate today) {
    if (!today.equals(day)) {
      opening = equity();
      day = today;
    }
    mark = valueOf(price);
    peak = peak.max(equity());
  }

  public record OrderFill(double qty, BigDecimal price, BigDecimal fee) {
    public OrderFill(double qty, double price, double fee) {
      this(qty, valueOf(price), valueOf(fee));
    }
  }

  public void apply(Side side, OrderFill fill) {
    if (!Double.isFinite(fill.qty)
        || fill.qty <= 0
        || fill.price.signum() <= 0
        || fill.fee.signum() < 0) throw new IllegalArgumentException("Некорректное исполнение");
    var quantity = valueOf(fill.qty);
    var amount = quantity.multiply(fill.price);
    if (side == Side.BUY) {
      var cost = amount.add(fill.fee);
      if (qty.signum() != 0 || cash.compareTo(cost) < 0)
        throw new IllegalStateException("Покупка недоступна");
      cash = cash.subtract(cost);
      qty = quantity;
      entry = cost.divide(qty, MathContext.DECIMAL128);
    } else if (side == Side.SELL) {
      var balance = cash.add(amount).subtract(fill.fee);
      var remaining = qty.subtract(quantity);
      var tolerance = new BigDecimal("1e-12");
      if (remaining.compareTo(tolerance.negate()) < 0 || balance.signum() < 0)
        throw new IllegalStateException("Продажа недоступна");
      cash = balance;
      qty = remaining;
      if (qty.compareTo(tolerance) < 0) {
        qty = ZERO;
        entry = ZERO;
      }
    } else throw new IllegalStateException("Нет направления сделки");
  }
}
