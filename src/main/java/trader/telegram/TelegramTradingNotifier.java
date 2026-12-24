package trader.telegram;

import org.springframework.stereotype.Component;
import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;
import trader.trading.TradingNotifier;

@Component
public record TelegramTradingNotifier(TelegramClient client) implements TradingNotifier {
  @Override
  public void cycleCompleted(trader.trading.CycleReport report) {
    client.sendOrThrow(CycleFormatter.format(report, report.nextAt()));
  }

  @Override
  public void orderSettled(String id, Side side, OrderFill fill) {
    client.send(
        id
            + (fill.qty() == 0
                ? " — заявка отменена"
                : (side == Side.BUY ? " — покупка " : " — продажа ")
                    + ("%.8f по %.2f, комиссия %.4f")
                        .formatted(fill.qty(), fill.price(), fill.fee())));
  }
}
