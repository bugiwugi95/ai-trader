package trader.research.service;

import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import trader.broker.service.PaperTradingService;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket.Frame;
import trader.market.model.TechnicalIndicators;
import trader.portfolio.model.Portfolio;
import trader.research.strategy.StrategyRegistry;
import trader.research.strategy.StrategyRegistry.Spec;
import trader.risk.service.RiskService;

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

  public record Candle(
      Instant start, double open, double high, double low, double close, long volume) {
    public Candle {
      Objects.requireNonNull(start);
      if (!(low > 0
          && low <= open
          && open <= high
          && low <= close
          && close <= high
          && high <= 1_000_000_000
          && volume >= 0)) throw new IllegalArgumentException("OHLCV");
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

  public enum Phase {
    FULL,
    IN_SAMPLE,
    VALIDATION,
    OUT_OF_SAMPLE
  }

  public record Range(int from, int until, Phase phase) {
    public Range {
      if (from < 0 || until <= from || phase == null)
        throw new IllegalArgumentException("Интервал");
    }
  }

  public record Trade(
      Instant entered,
      Instant exitBar,
      double quantity,
      BigDecimal entry,
      BigDecimal exit,
      BigDecimal net,
      BigDecimal fees,
      BigDecimal slippage,
      String reason) {}

  public record Metrics(
      BigDecimal profit,
      BigDecimal returnPct,
      BigDecimal drawdownPct,
      int trades,
      BigDecimal winPct,
      BigDecimal profitFactor,
      BigDecimal averageWin,
      BigDecimal averageLoss,
      BigDecimal fees,
      BigDecimal slippage) {}

  public record Result(Spec spec, Range range, Metrics metrics, List<Trade> trades) {}

  public Result run(Dataset data, Spec spec, Range range, int capital) {
    if (capital < 1
        || capital > 100_000_000
        || range.until > data.bars.size()
        || !StrategyRegistry.definition(spec.id(), spec.version()).frames().contains(data.frame))
      throw new IllegalArgumentException("Капитал, интервал или таймфрейм");
    var run = new Simulation(capital, spec);
    int warmup = Math.max(settings.rsi() + 1, settings.slow() + settings.signal());
    for (int i = range.from; i < range.until; i++) {
      var bar = data.bars.get(i);
      Side signal = signalAtOpen(data, spec, i, warmup);
      run.step(bar, signal, i == range.until - 1);
    }
    return new Result(spec, range, run.metrics(), List.copyOf(run.trades));
  }

  private Side signalAtOpen(Dataset data, Spec spec, int i, int warmup) {
    var bar = data.bars.get(i);

    // At open i, even the close of i is unavailable. A gap cancels pending signals.
    if (i >= warmup
        && data.bars.get(i - 1).start.plusSeconds(data.frame.seconds()).equals(bar.start)) {
      var prefix = data.bars.subList(Math.max(0, i - 128), i);
      var prices = prefix.stream().map(Candle::close).toList();
      return StrategyRegistry.signal(
          spec,
          TechnicalIndicators.of(prices, settings),
          prefix.stream().map(spec.shorted() ? Candle::low : Candle::high).toList());
    }
    return Side.HOLD;
  }

  private final class Simulation {
    final Portfolio p;
    final List<Trade> trades = new ArrayList<>();
    BigDecimal maxDrawdown = ZERO;
    Portfolio.OrderFill entryFill;
    BigDecimal entrySlip;
    Instant entered;

    final Spec spec;

    Simulation(int capital, Spec spec) {
      this.spec = spec;
      p = new Portfolio(capital);
    }

    void mark(double price, LocalDate day) {
      p.update(price, day);
      maxDrawdown = maxDrawdown.max(p.change(p.peak()).negate());
    }

    void step(Candle bar, Side signal, boolean last) {
      LocalDate day = bar.start.atZone(MSK).toLocalDate();
      mark(bar.open, day);
      if (entryFill != null) {
        String limit = risk.limit(p);
        if (!limit.isEmpty() || signal == spec.closing())
          sell(bar, bar.open, limit.isEmpty() ? "SIGNAL" : limit);
      } else if (signal == spec.opening()) {
        double qty = risk.size(p, Market.STOCK, Side.BUY);
        if (qty > 0) {
          entered = bar.start;
          entryFill = paper.execute(spec.opening(), qty, p.mark());
          entrySlip = entryFill.price().subtract(p.mark()).abs().multiply(valueOf(qty));
          p.apply(spec.action(), entryFill);
          mark(bar.open, day);
        }
      }
      if (entryFill != null) {
        // Gaps fill at open. When both boundaries are touched the stop takes precedence.
        boolean shorted = p.shorted();
        BigDecimal stop = stopPrice(shorted);
        BigDecimal target =
            p.entry()
                .multiply(
                    ONE.add(valueOf(shorted ? -settings.takeProfit() : settings.takeProfit())));
        double adverse = shorted ? bar.high : bar.low;
        double favorable = shorted ? bar.low : bar.high;
        boolean hitTarget =
            shorted
                ? valueOf(favorable).compareTo(target) <= 0
                : valueOf(favorable).compareTo(target) >= 0;
        boolean raised =
            !hitTarget
                && (shorted
                    ? valueOf(adverse).compareTo(stop) < 0
                    : valueOf(adverse).compareTo(stop) > 0);
        if (raised) {
          // Neither fixed boundary hit. Use the higher drawdown path, peak before trough.
          mark(favorable, day);
          stop = stopPrice(shorted);
        }
        if (shorted
            ? valueOf(adverse).compareTo(stop) >= 0
            : valueOf(adverse).compareTo(stop) <= 0) {
          double boundary = stop.doubleValue();
          if (!raised)
            boundary = shorted ? Math.max(bar.open, boundary) : Math.min(bar.open, boundary);
          sell(bar, boundary, "STOP");
        } else {
          mark(adverse, day);
          if (hitTarget) sell(bar, target.doubleValue(), "TARGET");
          else {
            mark(bar.close, day);
            String limit = risk.limit(p);
            if (!limit.isEmpty() || last) sell(bar, bar.close, last ? "END" : limit);
          }
        }
      }
      mark(bar.close, day);
    }

    private BigDecimal stopPrice(boolean shorted) {
      var qty = p.qty();
      BigDecimal stop = p.entry().multiply(ONE.subtract(valueOf(settings.stopLoss())));
      BigDecimal floor =
          p.peak()
              .multiply(ONE.subtract(valueOf(settings.drawdown())))
              .max(p.opening().multiply(ONE.subtract(valueOf(settings.dailyLoss()))));
      if (shorted) {
        stop =
            p.entry()
                .multiply(ONE.add(valueOf(settings.stopLoss())))
                .min(p.mark().add(p.equity().subtract(floor).divide(qty, DECIMAL128)));
      } else stop = stop.max(floor.subtract(p.cash()).divide(qty, DECIMAL128));
      return stop;
    }

    void sell(Candle bar, double raw, String reason) {
      LocalDate day = bar.start.atZone(MSK).toLocalDate();
      mark(raw, day);
      var fill = paper.execute(spec.closing(), entryFill.qty(), p.mark());
      var fees = entryFill.fee().add(fill.fee());
      var delta = fill.price().subtract(entryFill.price());
      var net = (p.shorted() ? delta.negate() : delta).multiply(p.qty()).subtract(fees);
      var slip = entrySlip.add(p.mark().subtract(fill.price()).abs().multiply(p.qty()));
      trades.add(
          new Trade(
              entered,
              bar.start,
              entryFill.qty(),
              entryFill.price(),
              fill.price(),
              net,
              fees,
              slip,
              reason));
      p.apply(TradeAction.CLOSE, fill);
      entryFill = null;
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
      return new Metrics(
          p.cash().subtract(p.initial()),
          p.change(p.initial()),
          maxDrawdown,
          trades.size(),
          average(valueOf(100L * wins), trades.size()),
          lost == 0 ? null : grossWins.divide(losses.negate(), DECIMAL128),
          average(grossWins, wins),
          average(losses, lost),
          fees,
          slip);
    }
  }

  static BigDecimal average(BigDecimal value, int count) {
    return count == 0 ? ZERO : value.divide(valueOf(count), DECIMAL128);
  }
}
