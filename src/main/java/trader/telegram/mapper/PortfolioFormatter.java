package trader.telegram.mapper;

import static trader.telegram.mapper.Ui.*;

import java.math.*;
import trader.config.TradingProperties.Side;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.ReportRepository.*;
import trader.trading.event.TradingNotifier.Receipt;

public final class PortfolioFormatter {
  private PortfolioFormatter() {}

  public static BigDecimal today(Portfolio p, PositionStats stats) {
    return p.equity().subtract(stats.opening() == null ? p.initial() : stats.opening());
  }

  public static String portfolio(String id, Portfolio p, PositionStats stats) {
    String position = p.qty().signum() == 0 ? "Открытых позиций нет"
        : (p.shorted() ? "Short" : "Long") + " · " + quantity(p.qty()) + " шт."
            + "\nВход " + amount(p.entry()) + " · оценка " + amount(p.mark())
            + "\nПо позиции " + signed(p.unrealized())
            + (p.shorted() ? "\nОбеспечение " + amount(p.collateral())
                + " · долг " + amount(p.liability()) : "");
    return "<b>"
        + strategy(id)
        + "</b>\nНачальный капитал: "
        + amount(p.initial())
        + "\nСтоимость портфеля: "
        + amount(p.equity())
        + "\nСвободные деньги: "
        + amount(p.cash())
        + "\nОбщая прибыль: "
        + signed(p.equity().subtract(p.initial()))
        + " · "
        + percent(p.change(p.initial()))
        + "\nСделок: "
        + stats.trades()
        + "\n\n"
        + position;
  }

  public static String returns(String id, Portfolio p, PositionStats stats) {
    return "<b>"
        + strategy(id)
        + "</b>\nСегодня: "
        + signed(today(p, stats))
        + "\nЗа всё время: "
        + signed(p.equity().subtract(p.initial()))
        + " · "
        + percent(p.change(p.initial()))
        + "\nПросадка от максимума: "
        + percent(p.change(p.peak()));
  }

  public static String trade(Trade t) {
    return date(t.time())
        + " · "
        + strategy(t.portfolio())
        + "\n"
        + (t.shortLeg()
            ? t.side() == Side.BUY ? "Закрытие Short" : "Открытие Short"
            : t.side() == Side.BUY ? "Открытие Long" : "Закрытие Long")
        + " · "
        + quantity(t.quantity())
        + " шт. × "
        + amount(t.price())
        + "\nСумма: "
        + amount(t.quantity().multiply(t.price()))
        + " · комиссия "
        + amount(t.fee())
        + (t.realized() == null ? "" : "\nРезультат " + signed(t.realized()));
  }

  public static String receipt(Receipt r) {
    var fill = r.fill();
    if (fill.qty() == 0) return "Заявка отменена · Сбербанк\n" + strategy(r.id());
    var qty = BigDecimal.valueOf(fill.qty());
    return "📈 <b>"
        + (r.side() == Side.BUY ? "Покупка · открытие Long" : "Продажа · закрытие Long")
        + " · Сбербанк</b>\n"
        + strategy(r.id())
        + "\n\nКоличество: "
        + quantity(qty)
        + " шт.\nЦена: "
        + amount(fill.price())
        + "\nСумма: "
        + amount(qty.multiply(fill.price()))
        + "\nКомиссия: "
        + amount(fill.fee())
        + (r.profit() == null ? "" : "\nРезультат после комиссий: " + signed(r.profit()))
        + "\nСвободные деньги: "
        + amount(r.balance())
        + "\n\nПричина: "
        + receiptReason(r)
        + ".";
  }

  private static String receiptReason(Receipt r) {
    if (r.reason().startsWith("GigaChat-") && r.reason().contains(": "))
      return "Решение модели: «" + html(r.reason().substring(r.reason().indexOf(": ") + 2)) + "»";
    return StrategyText.tradeReason(r.reason(), r.side());
  }
}
