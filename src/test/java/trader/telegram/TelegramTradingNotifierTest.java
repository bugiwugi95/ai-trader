package trader.telegram;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import trader.config.TradingProperties.Side;
import trader.portfolio.Portfolio.OrderFill;

class TelegramTradingNotifierTest {
  @Test
  void sendsExecutionAndCancellationMessages() {
    var client = mock(TelegramClient.class);
    var notifier = new TelegramTradingNotifier(client);
    notifier.orderSettled("SBER", Side.BUY, new OrderFill(10, 300, 3));
    notifier.orderSettled("SBER", Side.SELL, new OrderFill(0, 0, 0));
    verify(client).send("SBER — покупка %.8f по %.2f, комиссия %.4f".formatted(10d, 300d, 3d));
    verify(client).send("SBER — заявка отменена");
  }
}
