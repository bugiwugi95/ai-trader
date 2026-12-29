package trader.research;

import java.util.*;
import trader.config.TradingProperties.*;
import trader.market.SberMarket.Frame;
import trader.market.TechnicalIndicators;

/** Research permission never implies permission to open a position. */
public final class StrategyRegistry {
  private StrategyRegistry() {}

  public enum Id { NO_TRADE, TREND_FOLLOWING, MEAN_REVERSION, BREAKOUT }
  public enum Regime { UNKNOWN, TREND, RANGE, EXPANSION }
  public enum Status { APPROVED, RESEARCH_ONLY, BLOCKED }

  public record Definition(Id id, int version, String parameter, int minimum, int maximum,
      int defaultValue, Set<Frame> frames, Set<Regime> regimes, Set<PositionSide> directions,
      Status status, String entry, String exit, String cancel) {
    public boolean eligible(Frame frame, Regime regime, PositionSide side) {
      return status == Status.APPROVED && frames.contains(frame) && regimes.contains(regime)
          && directions.contains(side) && side != PositionSide.SHORT;
    }
  }

  private static final Set<Frame> ALL = Set.of(Frame.values());
  private static final Set<PositionSide> LONG = Set.of(PositionSide.LONG);
  public static final List<Definition> VERSIONS = List.of(
      new Definition(Id.NO_TRADE, 1, "none", 0, 0, 0, ALL, Set.of(Regime.values()),
          Set.of(PositionSide.FLAT), Status.APPROVED, "Не входить", "Защита Java остаётся",
          "Отменить намерение входа"),
      new Definition(Id.TREND_FOLLOWING, 1, "minSpreadBps", 0, 200, 0, ALL, Set.of(Regime.TREND),
          LONG, Status.RESEARCH_ONLY, "ALGO BUY и минимальный спред EMA", "ALGO SELL",
          "Нет восходящего тренда или сигнал устарел"),
      new Definition(Id.MEAN_REVERSION, 1, "entryRsi", 10, 40, 30, ALL, Set.of(Regime.RANGE),
          LONG, Status.RESEARCH_ONLY, "RSI не выше порога, цена ниже медленной EMA",
          "RSI от 50 или возврат к медленной EMA", "Выход из диапазона или сигнал устарел"),
      new Definition(Id.BREAKOUT, 1, "lookback", 5, 60, 20, ALL, Set.of(Regime.EXPANSION),
          LONG, Status.RESEARCH_ONLY, "Закрытие выше максимума N предыдущих свечей",
          "Закрытие ниже быстрой EMA", "Пробой отменён или сигнал устарел"));

  public record Spec(Id id, int version, int value) {
    public Spec {
      var d = definition(id, version);
      if (d.status == Status.BLOCKED || value < d.minimum || value > d.maximum)
        throw new IllegalArgumentException("Стратегия или параметр недоступны");
    }
  }

  public static Definition definition(Id id, int version) {
    return VERSIONS.stream().filter(d -> d.id == id && d.version == version).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Неизвестная версия стратегии"));
  }

  // The caller supplies only completed history. Regime tags guide future selection, not fitting.
  static Side signal(Spec spec, TechnicalIndicators data, List<Backtester.Candle> history) {
    return switch (spec.id) {
      case NO_TRADE -> Side.HOLD;
      case TREND_FOLLOWING -> data.side() == Side.BUY
          && (data.fast() / data.slow() - 1) * 10000 < spec.value ? Side.HOLD : data.side();
      case MEAN_REVERSION -> data.rsi() <= spec.value && data.price() < data.slow() ? Side.BUY
          : data.rsi() >= 50 || data.price() >= data.slow() ? Side.SELL : Side.HOLD;
      case BREAKOUT -> {
        int end = history.size() - 1;
        if (end < spec.value) yield Side.HOLD;
        double high = history.subList(end - spec.value, end).stream()
            .mapToDouble(Backtester.Candle::high).max().orElseThrow();
        yield data.price() > high ? Side.BUY : data.price() < data.fast() ? Side.SELL : Side.HOLD;
      }
    };
  }
}
