package trader.config;

import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("agent")
public record TradingProperties(
    boolean demo,
    int minutes,
    Set<Market> markets,
    Set<Mode> modes,
    boolean stockSandbox,
    boolean cryptoTestnet,
    Mode externalMode,
    double usdt,
    Model single,
    int calls,
    Long dailyTokens,
    Map<Model, Long> trading,
    Map<Model, Long> research,
    double confidence,
    int rsi,
    int fast,
    int slow,
    int signal,
    double lower,
    double upper,
    double position,
    double dailyLoss,
    double drawdown,
    double stopLoss,
    double takeProfit,
    double fee,
    double slippage) {
  public enum Market {
    STOCK,
    CRYPTO;

    public String symbol() {
      return this == STOCK ? "SBER" : "BTCUSDT";
    }

    public double step() {
      return this == STOCK ? 10 : 0.000001;
    }

    public String currency() {
      return this == STOCK ? "₽" : "USDT";
    }
  }

  public enum Mode {
    ALGO,
    SINGLE,
    CASCADE,
    MULTI_AGENT
  }

  public enum Purpose {
    TRADING,
    RESEARCH
  }

  public enum TradeAction {
    OPEN_LONG,
    OPEN_SHORT,
    CLOSE,
    HOLD
  }

  public enum PositionSide {
    LONG,
    SHORT,
    FLAT
  }

  public enum AgentRole {
    OBSERVER,
    RESEARCHER,
    TRADER,
    REVIEWER
  }

  public enum Model {
    LITE("GigaChat-2"),
    PRO("GigaChat-2-Pro"),
    MAX("GigaChat-2-Max"),
    ULTRA("GigaChat-3-Ultra");
    public final String id;

    Model(String id) {
      this.id = id;
    }
  }

  public enum Side {
    BUY,
    SELL,
    HOLD
  }

  public TradingProperties {
    if (!(minutes > 0
        && calls >= 1
        && calls <= 4
        && (dailyTokens == null || dailyTokens >= 0)
        && trading.values().stream().allMatch(v -> v >= 0)
        && research.values().stream().allMatch(v -> v >= 0)
        && usdt > 0
        && Double.isFinite(usdt)
        && fast > 0
        && slow > fast
        && signal > 0
        && rsi > 1
        && slow + signal <= 60
        && rsi < 60
        && lower >= 0
        && lower < upper
        && upper <= 100
        && !markets.isEmpty()
        && !modes.isEmpty())) throw new IllegalArgumentException("Неверные параметры стратегии");
    for (double x : new double[] {position, dailyLoss, drawdown, stopLoss, takeProfit, confidence})
      if (!(x > 0 && x <= 1)) throw new IllegalArgumentException("Проверьте лимиты");
    if (!(fee >= 0 && fee < 1 && slippage >= 0 && slippage < 1))
      throw new IllegalArgumentException("Проверьте издержки");
  }

  public long tokenLimit(Model model, Purpose purpose) {
    return (purpose == Purpose.TRADING ? trading : research).getOrDefault(model, 0L);
  }

  public long totalLimit() {
    long sum = 0;
    for (var model : Model.values())
      for (var purpose : Purpose.values()) sum = Math.addExact(sum, tokenLimit(model, purpose));
    return dailyTokens == null ? sum : Math.min(sum, dailyTokens);
  }

  public boolean offlineDemo() {
    String token = System.getenv("TELEGRAM_BOT_TOKEN");
    return demo && (token == null || token.isBlank());
  }

  public boolean external(Market m, Mode mode) {
    return !demo
        && mode != Mode.MULTI_AGENT
        && mode == externalMode
        && (m == Market.STOCK ? stockSandbox : cryptoTestnet);
  }

  public Set<String> experiments() {
    var names = new HashSet<String>();
    for (var market : markets) for (var mode : modes) names.add(experiment(market, mode));
    return Set.copyOf(names);
  }

  private String experiment(Market m, Mode mode) {
    return demo ? "ДЕМО" : external(m, mode) ? m == Market.STOCK ? "Песочница" : "Testnet" : "Вирт";
  }

  public String id(Market m, Mode mode) {
    return portfolioId(experiment(m, mode), m, mode, single);
  }

  // Include earlier single-model portfolios only for protection and reconciliation.
  public java.util.Map<String, Mode> maintenanceIds(Market market) {
    var ids = new java.util.LinkedHashMap<String, Mode>();
    for (var mode : modes) ids.put(id(market, mode), mode);
    ids.put(id(market, Mode.CASCADE), Mode.CASCADE);
    for (var model : Model.values())
      ids.put(portfolioId(experiment(market, Mode.SINGLE), market, Mode.SINGLE, model), Mode.SINGLE);
    return ids;
  }

  public static String portfolioId(String experiment, Market m, Mode mode, Model single) {
    return experiment
        + " "
        + m.symbol()
        + " "
        + switch (mode) {
          case ALGO -> "Алго";
          case SINGLE -> single.id;
          case CASCADE -> "Каскад";
          case MULTI_AGENT -> "MULTI_AGENT";
        };
  }

  public static String secret(String name) {
    String s = System.getenv(name);
    if (s == null || s.isBlank()) throw new IllegalStateException("Нет настройки " + name);
    return s;
  }
}
