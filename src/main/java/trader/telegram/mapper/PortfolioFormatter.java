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
    if (p.shorted())
      return "<b>"
          + strategy(id)
          + "</b> · SHORT "
          + quantity(p.qty())
          + " шт.\nВход "
          + amount(p.entry())
          + " · цена "
          + amount(p.mark())
          + "\nОбеспечение "
          + amount(p.collateral())
          + " · обязательство "
          + amount(p.liability())
          + "\nКапитал "
          + amount(p.equity())
          + " · PnL "
          + signed(p.unrealized());
    var value = p.qty().multiply(p.mark());
    String position =
        p.qty().signum() == 0
            ? "Открытых позиций нет"
            : "Сбербанк · "
                + quantity(p.qty())
                + " шт.\nЦена покупки: "
                + (stats.purchasePrice() == null ? "нет данных" : amount(stats.purchasePrice()))
                + "\nЦена сейчас: "
                + amount(p.mark())
                + "\nСтоимость позиции: "
                + amount(value);
    return "<b>"
        + strategy(id)
        + "</b>\nНачальный капитал: "
        + amount(p.initial())
        + "\nСтоимость портфеля: "
        + amount(p.equity())
        + "\nСвободные деньги: "
        + amount(p.cash())
        + "\nСтоимость акций: "
        + amount(value)
        + "\nОбщая прибыль: "
        + signed(p.equity().subtract(p.initial()))
        + "\nДоходность: "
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
        + "\nОт максимума: "
        + percent(p.change(p.peak()));
  }

  public static String trade(Trade t) {
    return date(t.time())
        + " · "
        + strategy(t.portfolio())
        + "\n"
        + (t.side() == Side.BUY ? "Покупка" : "Продажа")
        + " · "
        + quantity(t.quantity())
        + " шт. × "
        + amount(t.price())
        + "\nСумма: "
        + amount(t.quantity().multiply(t.price()))
        + " · комиссия "
        + amount(t.fee());
  }

  public static String receipt(Receipt r) {
    var fill = r.fill();
    if (fill.qty() == 0) return "Заявка отменена · Сбербанк\n" + strategy(r.id());
    var qty = BigDecimal.valueOf(fill.qty());
    return "📈 <b>"
        + (r.side() == Side.BUY ? "Покупка" : "Продажа")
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
