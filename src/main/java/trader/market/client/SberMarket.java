package trader.market.client;

import java.time.*;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import trader.config.TradingProperties;
import trader.market.client.MarketDataProvider.Quote;
import trader.market.model.TechnicalIndicators;
import trader.research.strategy.StrategyRegistry;

@Component
public final class SberMarket {
  public enum Type {
    PRICE_UPDATED,
    CANDLE_CLOSED,
    MARKET_STATUS_CHANGED,
    VOLUME_SPIKE,
    VOLATILITY_CHANGED,
    REGIME_CHANGED,
    DATA_STALE,
    CONNECTION_LOST,
    STOP_LOSS_TRIGGERED,
    TAKE_PROFIT_TRIGGERED
  }

  public enum Frame {
    M1(60, "1_MIN", 1),
    M5(300, "5_MIN", 1),
    M15(900, "15_MIN", 7),
    H1(3600, "HOUR", 7);

    final int seconds;
    final String interval;
    final int days;

    public int days() {
      return days;
    }

    public String interval() {
      return interval;
    }

    public int seconds() {
      return seconds;
    }

    Frame(int seconds, String interval, int days) {
      this.seconds = seconds;
      this.interval = "CANDLE_INTERVAL_" + interval;
      this.days = days;
    }
  }

  public record Event(Type type, Instant at, Frame frame, double price) {}

  record Bar(long start, double close, long volume, double high, double low, double open) {
    Bar(long start, double close, long volume, double high, double low) {
      this(start, close, volume, high, low, close);
    }

    Bar(long start, double close, long volume) {
      this(start, close, volume, close, close);
    }

    Bar {
      if (start < 0
          || !Double.isFinite(close)
          || close <= 0
          || volume < 0
          || !Double.isFinite(high)
          || !(low <= open && open <= high) || high < close
          || !(low > 0 && low <= close)) throw new IllegalArgumentException("Некорректная свеча");
    }
  }

  static final int CAPACITY = 128;
  private final ApplicationEventPublisher events;
  private final TradingProperties properties;
  private final Map<Frame, NavigableMap<Long, Bar>> history = new EnumMap<>(Frame.class);
  private final Map<Frame, TechnicalIndicators> indicators = new EnumMap<>(Frame.class);
  private final Map<Frame, Long> published = new EnumMap<>(Frame.class);
  private final Map<Frame, Long> gaps = new EnumMap<>(Frame.class);
  private long sessionStart;
  private Instant statusAt = Instant.EPOCH;
  private boolean open, stale = true;
  private Instant interrupted = Instant.EPOCH;
  private Instant newest = Instant.EPOCH;
  private Quote last;

  SberMarket(ApplicationEventPublisher events, TradingProperties properties) {
    this.events = events;
    this.properties = properties;
    for (Frame frame : Frame.values()) history.put(frame, new TreeMap<>());
  }

  synchronized void status(boolean trading, Instant at) {
    if (!at.isAfter(statusAt)) return;
    statusAt = at;
    if (open == trading) return;
    open = trading;
    interrupted = at;
    sessionStart = at.getEpochSecond();
    gaps.clear();
    last = null;
    stale = true;
    events.publishEvent(new Event(Type.MARKET_STATUS_CHANGED, at, null, 0));
  }

  synchronized boolean trading(Instant now) {
    return open && now.isBefore(statusAt.plusSeconds(35));
  }

  synchronized boolean price(Quote q, Instant now) {
    if (!trading(now)
        || q.at().isAfter(now.plusSeconds(5))
        || !now.isBefore(q.at().plusSeconds(60))
        || q.at().isBefore(newest)
        || last != null && q.at().equals(newest)) return false;
    newest = q.at();
    last = q;
    stale = false;
    events.publishEvent(new Event(Type.PRICE_UPDATED, q.at(), null, q.price()));
    return true;
  }

  // Telegram reads must never publish DATA_STALE or trigger replanning.
  public synchronized Optional<Quote> freshQuote(Instant now) {
    return trading(now) && last != null && !last.at().isAfter(now)
            && now.isBefore(last.at().plusSeconds(60))
        ? Optional.of(last) : Optional.empty();
  }

  public synchronized Quote current(Instant now) {
    if (trading(now) && last != null && now.isBefore(last.at().plusSeconds(60))) return last;
    if (!stale) {
      interrupted = now;
      events.publishEvent(new Event(Type.DATA_STALE, now, null, 0));
    }
    stale = true;
    throw new IllegalStateException("Нет актуальной цены SBER или открытой сессии");
  }

  public synchronized boolean invalidatedAfter(Instant captured) {
    return interrupted.isAfter(captured);
  }

  synchronized void disconnected() {
    interrupted = Instant.now();
    last = null;
    stale = true;
    events.publishEvent(new Event(Type.CONNECTION_LOST, Instant.now(), null, 0));
  }

  synchronized long from(Frame frame, Instant now) {
    var bars = history.get(frame);
    long floor = now.minus(Duration.ofDays(frame.days)).getEpochSecond();
    return bars.isEmpty()
        ? floor
        : Math.max(floor, gaps.getOrDefault(frame, bars.lastKey()) - frame.seconds);
  }

  synchronized boolean due(Frame frame, Instant now) {
    var bars = history.get(frame);
    return gaps.containsKey(frame)
        || bars.isEmpty()
        || bars.lastKey() + 2L * frame.seconds <= now.getEpochSecond();
  }

  synchronized void merge(Frame frame, List<Bar> batch, Instant now) {
    var bars = history.get(frame);

    for (var bar : batch) {
      if (bar.start + frame.seconds > now.getEpochSecond()) continue;
      bars.putIfAbsent(bar.start, bar);
      if (bars.size() > CAPACITY) bars.pollFirstEntry();
    }
    // Detect holes within the observed trading session only, never synthesize prices.
    gaps.remove(frame);
    long previous = -1;
    for (long time : bars.tailMap(sessionStart, true).keySet()) {
      if (previous >= 0 && time - previous > frame.seconds) {
        gaps.put(frame, previous + frame.seconds);
        indicators.remove(frame);
        return;
      }
      previous = time;
    }
    if (bars.isEmpty()
        || bars.size() < Math.max(properties.rsi() + 1, properties.slow() + properties.signal()))
      return;
    var prices = bars.values().stream().map(Bar::close).toList();
    var next = TechnicalIndicators.of(prices, properties);
    var old = indicators.put(frame, next);
    Bar latest = bars.lastEntry().getValue();
    if (latest.start <= published.getOrDefault(frame, -1L) || due(frame, now)) return;
    published.put(frame, latest.start);
    var end = Instant.ofEpochSecond(latest.start + frame.seconds);
    events.publishEvent(new Event(Type.CANDLE_CLOSED, end, frame, latest.close));
    if (old == null) return;
    var window = bars.descendingMap().values().stream().limit(21).toList();
    double mean = window.stream().skip(1).mapToLong(Bar::volume).average().orElse(0);
    if (mean > 0 && latest.volume > 3 * mean)
      events.publishEvent(new Event(Type.VOLUME_SPIKE, end, frame, latest.close));
    if (window.size() >= 3) {
      double total = 0;
      for (int i = 1; i < window.size() - 1; i++)
        total += Math.abs(window.get(i).close / window.get(i + 1).close - 1);
      if (Math.abs(latest.close / window.get(1).close - 1)
          > Math.max(0.001, 3 * total / (window.size() - 2)))
        events.publishEvent(new Event(Type.VOLATILITY_CHANGED, end, frame, latest.close));
    }
    if (Double.compare(old.fast(), old.slow()) != Double.compare(next.fast(), next.slow()))
      events.publishEvent(new Event(Type.REGIME_CHANGED, end, frame, latest.close));
  }

  public synchronized Map<Frame, List<List<Number>>> candles(View view) {
    var result = new EnumMap<Frame, List<List<Number>>>(Frame.class);
    view.starts().forEach((frame, last) -> {
      var rows = history.get(frame).headMap(last, true).descendingMap().values().stream()
          .limit(10).map(b -> List.<Number>of(b.start, b.open, b.high, b.low, b.close, b.volume))
          .toList().reversed();
      result.put(frame, rows);
    });
    return result;
  }

  public record View(
      Quote quote, Map<Frame, TechnicalIndicators> frames, Map<Frame, Long> starts) {}

  public synchronized View view(Instant now) {
    var quote = current(now);
    var frames = new EnumMap<Frame, TechnicalIndicators>(Frame.class);
    var starts = new EnumMap<Frame, Long>(Frame.class);
    indicators.forEach(
        (frame, value) -> {
          if (!due(frame, now)) {
            frames.put(frame, value);
            starts.put(frame, history.get(frame).lastKey());
          }
        });
    if (frames.size() < 2 || quote.at().isAfter(now)) throw new IllegalStateException();
    return new View(quote, Map.copyOf(frames), Map.copyOf(starts));
  }

  public synchronized TradingProperties.Side signal(
      Frame frame, StrategyRegistry.Spec spec, Instant now) {
    var data = view(now).frames().get(frame);
    if (data == null) throw new IllegalStateException();
    var highs =
        history.get(frame).values().stream().map(spec.shorted() ? Bar::low : Bar::high).toList();
    return StrategyRegistry.signal(spec, data, highs);
  }

  public synchronized Optional<TechnicalIndicators> indicators(Frame frame) {
    return Optional.ofNullable(indicators.get(frame));
  }

  synchronized SortedMap<Long, Double> closes(Frame frame, Instant now) {
    var prices = new TreeMap<Long, Double>();
    if (trading(now) && !due(frame, now) && indicators.containsKey(frame)) {
      current(now);
      history.get(frame).forEach((time, bar) -> prices.put(time, bar.close));
    }
    return prices;
  }
}
