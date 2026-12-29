package trader.portfolio.model;

import static java.math.BigDecimal.*;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import java.math.*;
import java.time.LocalDate;
import trader.config.TradingProperties.*;

@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
public class Portfolio {
  private BigDecimal cash, initial, qty = ZERO, entry = ZERO, mark = ZERO, peak, opening;
  private long candle = -1;
  private long openedMillis;

  public void recordOpeningTime(long time) {
    openedMillis = time;
  }

  public long openedMillis() {
    return openedMillis;
  }

  private LocalDate day;
  @com.fasterxml.jackson.annotation.JsonIgnore private long revision;
  @com.fasterxml.jackson.annotation.JsonIgnore private long generation;

  private BigDecimal collateral = ZERO, proceeds = ZERO;
  private java.util.UUID positionPlan;

  public java.util.UUID positionPlan() {
    return positionPlan;
  }

  public BigDecimal collateral() {
    return collateral;
  }

  public BigDecimal liability() {
    return shorted() ? mark.multiply(qty) : ZERO;
  }

  public boolean shorted() {
    return collateral.signum() > 0;
  }

  public PositionSide positionSide() {
    if (qty.signum() < 0) throw new IllegalStateException();
    return qty.signum() == 0
        ? PositionSide.FLAT
        : shorted() ? PositionSide.SHORT : PositionSide.LONG;
  }

  public BigDecimal unrealized() {
    return shorted() ? proceeds.subtract(liability()) : mark.subtract(entry).multiply(qty);
  }

  public BigDecimal realized() {
    return equity().subtract(initial).subtract(unrealized());
  }

  public long revision() {
    return revision;
  }

  public long generation() {
    return generation;
  }

  public void restoreVersion(long revision, long generation) {
    this.revision = revision;
    this.generation = generation;
  }

  public void saved() {
    revision++;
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
    return shorted() ? cash.add(collateral).add(unrealized()) : cash.add(qty.multiply(mark));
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

  // Short proceeds stay in escrow. The trader cannot reinvest them.
  public void apply(TradeAction action, OrderFill fill) {
    if (action == TradeAction.OPEN_LONG) {
      apply(Side.BUY, fill);
      return;
    }
    if (action == TradeAction.CLOSE && !shorted()) {
      apply(Side.SELL, fill);
      return;
    }
    if (!Double.isFinite(fill.qty)
        || fill.qty <= 0
        || fill.price.signum() <= 0
        || fill.fee.signum() < 0) throw new IllegalArgumentException();
    var quantity = valueOf(fill.qty);
    var amount = fill.price.multiply(quantity);
    if (action == TradeAction.OPEN_SHORT) {
      var margin = mark.max(fill.price).multiply(quantity);
      if (qty.signum() != 0
          || amount.compareTo(fill.fee) <= 0
          || cash.compareTo(margin.add(fill.fee)) < 0)
        throw new IllegalStateException("Нет полного покрытия");
      collateral = margin;
      cash = cash.subtract(margin);
      proceeds = amount.subtract(fill.fee);
      qty = quantity;
      entry = proceeds.divide(qty, MathContext.DECIMAL128);
    } else if (action == TradeAction.CLOSE && qty.compareTo(quantity) == 0) {
      // A gap can exhaust equity. Preserve the deficit and forbid new exposure.
      cash = cash.add(collateral).add(proceeds).subtract(amount).subtract(fill.fee);
      qty = entry = collateral = proceeds = ZERO;
      positionPlan = null;
    } else throw new IllegalStateException("Недопустимый переход");
  }

  public void opened(java.util.UUID plan, long time) {
    positionPlan = plan;
    openedMillis = time;
  }

  public void apply(Side side, OrderFill fill) {
    if (shorted()) throw new IllegalStateException("Требуется выкуп SHORT");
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
        positionPlan = null;
        entry = ZERO;
      }
    } else throw new IllegalStateException("Нет направления сделки");
  }
}
