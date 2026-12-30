package trader.telegram.mapper;

import java.math.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

public final class Ui {
  private Ui() {}

  public static final ZoneId ZONE = ZoneId.of("Europe/Samara");
  private static final Locale RU = Locale.forLanguageTag("ru-RU");

  public static String time(Instant t) {
    return t == null
        ? "не назначен"
        : DateTimeFormatter.ofPattern("HH:mm").withZone(ZONE).format(t);
  }

  public static String date(Instant t) {
    return t == null
        ? "нет данных"
        : DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZONE).format(t);
  }

  public static String number(Number value, int scale) {
    return String.format(RU, "%,." + scale + "f", value).replace('\u00a0', ' ');
  }

  public static String count(long n) {
    return String.format(RU, "%,d", n).replace('\u00a0', ' ');
  }

  public static String amount(BigDecimal value) {
    return number(value, 2) + " ₽";
  }

  public static String signed(BigDecimal value) {
    return (value.signum() > 0 ? "+" : "") + amount(value);
  }

  public static String percent(BigDecimal value) {
    return (value.signum() > 0 ? "+" : "") + number(value, 2) + "%";
  }

  public static String quantity(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString().replace('.', ',');
  }

  public static String html(String raw) {
    return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  public static String model(String id) {
    return switch (id) {
      case "GigaChat-2" -> "GigaChat Lite";
      case "GigaChat-2-Pro" -> "GigaChat Pro";
      case "GigaChat-2-Max" -> "GigaChat Max";
      case "GigaChat-3-Ultra" -> "GigaChat Ultra";
      default -> html(id);
    };
  }

  // Legacy reports retain their original portfolio keys, even after a model switch.
  private record Label(Mode mode, String title) {}

  private static final Map<String, Label> LABELS = new HashMap<>();

  static {
    for (String experiment : List.of("ДЕМО", "Вирт", "Песочница", "Testnet"))
      for (var market : Market.values())
        for (var mode : Mode.values())
          for (var single : Model.values()) {
            String title =
                switch (mode) {
                  case ALGO -> "📈 Обычный алгоритм";
                  case CASCADE -> "🧠 Каскад моделей";
                  case SINGLE -> "🤖 " + model(single.id);
                  case MULTI_AGENT -> "ИИ";
                };
            LABELS.put(
                TradingProperties.portfolioId(experiment, market, mode, single),
                new Label(mode, title));
          }
  }

  public static boolean isAlgo(String id) {
    var label = LABELS.get(id);
    return label != null && label.mode == Mode.ALGO;
  }

  public static String plan(trader.shadow.model.TradingPlan plan) {
    var d = plan.decision();
    String action = switch (d.action()) {
      case OPEN_LONG -> "Длинная позиция";
      case OPEN_SHORT -> "Короткая позиция";
      case CLOSE -> "Закрытие позиции";
      case HOLD -> "Ожидание";
    };
    boolean close = d.action() == TradeAction.CLOSE;
    return action + (close ? "\nВыход " : "\nВход ") + amount(d.low()) + " – " + amount(d.high())
        + (close ? "" : "\nЦель " + amount(d.target()) + " · стоп " + amount(d.stop())
            + "\nОтмена до входа при касании " + amount(d.cancelAt()) + " или цели")
        + "\n" + html(d.reason()) + "\nДо " + date(plan.expires()) + " по Самаре";
  }

  public static String strategy(String id) {
    var label = LABELS.get(id);
    return label == null ? html(id) : label.title;
  }

  public static String action(Side side) {
    if (side == null) return "Нет решения";
    return switch (side) {
      case BUY -> "Купить";
      case SELL -> "Продать";
      case HOLD -> "Подождать";
    };
  }

  // Formatting tags never span lines. Count HTML entities conservatively.
  public static List<String> pages(String text) {
    List<String> pages = new ArrayList<>();
    var page = new StringBuilder();
    for (String line : text.split("\n")) {
      if (page.length() + line.length() + 1 > 4000 && !page.isEmpty()) {
        pages.add(page.toString().strip());
        page.setLength(0);
      }
      if (line.length() > 4000) throw new IllegalArgumentException("Слишком длинная строка");
      page.append(line).append('\n');
    }
    if (!page.isEmpty()) pages.add(page.toString().strip());
    return pages;
  }
}
