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
    int dailyTokens,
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
    CASCADE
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
        && dailyTokens >= 0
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

  public int tokenLimit() {
    return Math.min(dailyTokens, 10000);
  }

  public boolean offlineDemo() {
    String token = System.getenv("TELEGRAM_BOT_TOKEN");
    return demo && (token == null || token.isBlank());
  }

  public boolean external(Market m, Mode mode) {
    return !demo && mode == externalMode && (m == Market.STOCK ? stockSandbox : cryptoTestnet);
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
    return experiment(m, mode)
        + " "
        + m.symbol()
        + " "
        + (mode == Mode.ALGO ? "Алго" : mode == Mode.CASCADE ? "Каскад" : single.id);
  }

  public static String secret(String name) {
    String s = System.getenv(name);
    if (s == null || s.isBlank()) throw new IllegalStateException("Нет настройки " + name);
    return s;
  }
}
