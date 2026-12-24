package trader.risk;

import org.springframework.stereotype.Component;
import trader.config.Options;
import trader.config.Options.*;
import trader.portfolio.Book;

@Component
public record Risk(Options c) {
  public String limit(Book b) {
    if (b.equity() <= b.peak * (1 - c.drawdown())) return "Максимальная просадка";
    if (b.equity() <= b.opening * (1 - c.dailyLoss())) return "Дневной убыток";
    if (b.qty > 0 && b.mark <= b.entry * (1 - c.stopLoss())) return "Стоп-лосс";
    if (b.qty > 0 && b.mark >= b.entry * (1 + c.takeProfit())) return "Фиксация прибыли";
    return "";
  }

  public double size(Book b, Market market, Side side) {
    if (side == Side.SELL) return b.qty;
    if (side != Side.BUY || b.qty > 0 || !limit(b).isEmpty()) return 0;
    double budget = Math.min(b.cash, c.position() * b.equity());
    return Math.floor(budget / (b.mark * (1 + c.slippage()) * (1 + c.fee())) / market.step())
        * market.step();
  }
}
