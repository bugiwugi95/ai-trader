package trader.research;

import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import trader.broker.PaperTradingService;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.SberMarket.Frame;
import trader.market.TechnicalIndicators;
import trader.portfolio.Portfolio;
import trader.research.StrategyRegistry.Spec;
import trader.risk.RiskService;

/** Deterministic SBER simulator. No application clock, HTTP, trading repository or broker. */
public final class Backtester {
  public static final int MAX_BARS = 5000;
  static final ZoneId MSK = ZoneId.of("Europe/Moscow");
  private final TradingProperties settings;
  private final RiskService risk;
  private final PaperTradingService paper;

  public Backtester(TradingProperties settings) {
    this.settings = settings;
    risk = new RiskService(settings);
    paper = new PaperTradingService(settings);
  }

  public record Candle(Instant start, double open, double high, double low, double close, long volume) {
    public Candle {
      Objects.requireNonNull(start);
      if (!(low > 0 && low <= open && open <= high && low <= close && close <= high
          && high <= 1_000_000_000 && volume >= 0)) throw new IllegalArgumentException("OHLCV");
    }
  }

  public record Dataset(String source, Frame frame, List<Candle> bars) {
    public Dataset {
      if (source.isBlank() || source.length() > 120 || bars.isEmpty() || bars.size() > MAX_BARS)
        throw new IllegalArgumentException("Размер набора или источник");
      bars = List.copyOf(bars);
      Instant end = Instant.MIN;
      for (var bar : bars) {
        if (bar.start.isBefore(end)) throw new IllegalArgumentException("Порядок свечей");
        end = bar.start.plusSeconds(frame.seconds());
      }
    }
  }

  public enum Phase { FULL, IN_SAMPLE, VALIDATION, OUT_OF_SAMPLE }
  public record Range(int from, int until, Phase phase) {
    public Range {
      if (from < 0 || until <= from || phase == null) throw new IllegalArgumentException("Интервал");
    }
  }
  public record Trade(Instant entered, Instant exitBar, double quantity, BigDecimal entry,
      BigDecimal exit, BigDecimal net, BigDecimal fees, BigDecimal slippage, String reason) {}
  public record Metrics(BigDecimal profit, BigDecimal returnPct, BigDecimal drawdownPct, int trades,
      BigDecimal winPct, BigDecimal profitFactor, BigDecimal averageWin, BigDecimal averageLoss,
      BigDecimal fees, BigDecimal slippage) {}
  public record Result(Spec spec, Range range, Metrics metrics, List<Trade> trades) {}

  public Result run(Dataset data, Spec spec, Range range, int capital) {
    if (capital < 1 || capital > 100_000_000 || range.until > data.bars.size()
        || !StrategyRegistry.definition(spec.id(), spec.version()).frames().contains(data.frame))
      throw new IllegalArgumentException("Капитал, интервал или таймфрейм");
    var run = new Simulation(capital);
    int warmup = Math.max(settings.rsi() + 1, settings.slow() + settings.signal());
    for (int i = range.from; i < range.until; i++) {
      var bar = data.bars.get(i);
      Side signal = Side.HOLD;
      // At open i, even the close of i is unavailable. A gap cancels pending signals.
      if (i >= warmup && data.bars.get(i - 1).start.plusSeconds(data.frame.seconds()).equals(bar.start)) {
        var prefix = data.bars.subList(Math.max(0, i - 128), i);
        var prices = prefix.stream().map(Candle::close).toList();
        signal = StrategyRegistry.signal(spec, TechnicalIndicators.of(prices, settings),
            prefix.stream().map(Candle::high).toList());
      }
      run.step(bar, signal, i == range.until - 1);
    }
    return new Result(spec, range, run.metrics(), List.copyOf(run.trades));
  }

  private final class Simulation {
    final Portfolio p;
    final List<Trade> trades = new ArrayList<>();
    BigDecimal maxDrawdown = ZERO;
    Portfolio.OrderFill buy;
    BigDecimal buySlip;
    Instant entered;

    Simulation(int capital) {
      p = new Portfolio(capital);
    }

    void mark(double price, LocalDate day) {
      p.update(price, day);
      maxDrawdown = maxDrawdown.max(p.change(p.peak()).negate());
    }

    void step(Candle bar, Side signal, boolean last) {
      LocalDate day = bar.start.atZone(MSK).toLocalDate();
      mark(bar.open, day);
      if (buy != null) {
        String limit = risk.limit(p);
        if (!limit.isEmpty() || signal == Side.SELL)
          sell(bar, bar.open, limit.isEmpty() ? "SIGNAL" : limit);
      } else if (signal == Side.BUY) {
        double qty = risk.size(p, Market.STOCK, Side.BUY);
        if (qty > 0) {
          entered = bar.start;
          buy = paper.execute(Side.BUY, qty, p.mark());
          buySlip = buy.price().subtract(p.mark()).multiply(valueOf(qty));
          p.apply(Side.BUY, buy);
          mark(bar.open, day);
        }
      }
      if (buy != null) {
        // Adverse move first. A gap was handled at open. Fill at the first risk boundary.
        var qty = p.qty();
        BigDecimal stop = p.entry().multiply(ONE.subtract(valueOf(settings.stopLoss())));
        BigDecimal floor = p.peak().multiply(ONE.subtract(valueOf(settings.drawdown())))
            .max(p.opening().multiply(ONE.subtract(valueOf(settings.dailyLoss()))));
        stop = stop.max(floor.subtract(p.cash()).divide(qty, DECIMAL128));
        BigDecimal target = p.entry().multiply(ONE.add(valueOf(settings.takeProfit())));
        if (valueOf(bar.low).compareTo(stop) <= 0)
          sell(bar, Math.min(bar.open, stop.doubleValue()), "STOP");
        else {
          mark(bar.low, day);
          if (valueOf(bar.high).compareTo(target) >= 0) sell(bar, target.doubleValue(), "TARGET");
          else {
            mark(bar.high, day);
            mark(bar.close, day);
            String limit = risk.limit(p);
            if (!limit.isEmpty() || last) sell(bar, bar.close, last ? "END" : limit);
          }
        }
      }
      mark(bar.close, day);
    }

    void sell(Candle bar, double raw, String reason) {
      LocalDate day = bar.start.atZone(MSK).toLocalDate();
      mark(raw, day);
      var fill = paper.execute(Side.SELL, buy.qty(), p.mark());
      var fees = buy.fee().add(fill.fee());
      var net = fill.price().subtract(buy.price()).multiply(p.qty()).subtract(fees);
      var slip = buySlip.add(p.mark().subtract(fill.price()).multiply(p.qty()));
      trades.add(new Trade(entered, bar.start, buy.qty(), buy.price(), fill.price(), net, fees, slip, reason));
      p.apply(Side.SELL, fill);
      buy = null;
      mark(raw, day);
    }

    Metrics metrics() {
      BigDecimal grossWins = ZERO, losses = ZERO, fees = ZERO, slip = ZERO;
      int wins = 0, lost = 0;
      for (Trade trade : trades) {
        if (trade.net.signum() > 0) {
          wins++;
          grossWins = grossWins.add(trade.net);
        } else if (trade.net.signum() < 0) {
          lost++;
          losses = losses.add(trade.net);
        }
        fees = fees.add(trade.fees);
        slip = slip.add(trade.slippage);
      }
      return new Metrics(p.cash().subtract(p.initial()), p.change(p.initial()), maxDrawdown,
          trades.size(), average(valueOf(100L * wins), trades.size()),
          lost == 0 ? null : grossWins.divide(losses.negate(), DECIMAL128),
          average(grossWins, wins), average(losses, lost), fees, slip);
    }
  }

  static BigDecimal average(BigDecimal value, int count) {
    return count == 0 ? ZERO : value.divide(valueOf(count), DECIMAL128);
  }
}
