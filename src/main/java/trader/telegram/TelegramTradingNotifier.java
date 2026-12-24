package trader.telegram;

import org.springframework.stereotype.Component;
import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;
import trader.trading.TradingNotifier;

@Component
public record TelegramTradingNotifier(TelegramClient client) implements TradingNotifier {
  @Override
  public void marketUnavailable(String symbol) {
    client.send(symbol + " — нет свежих данных или ошибка API, сделки пропущены");
  }

  @Override
  public void analysisFailed(String id) {
    client.send(
        id + " — ошибка анализа, лимит или нет подтверждения заявки. Проверьте /status и /tokens");
  }

  @Override
  public void riskLimitReached(String id, String limit) {
    client.send(id + " — " + limit);
  }

  @Override
  public void insufficientBalance(String id) {
    client.send(id + " — лимита или баланса недостаточно для покупки");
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
