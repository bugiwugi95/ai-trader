package trader.telegram;

import org.springframework.stereotype.Component;
import trader.trading.*;

@Component
public record TelegramTradingNotifier(TelegramClient client, PortfolioReportService reports)
    implements TradingNotifier {
  @Override
  public void cycleCompleted(CycleReport report) {
    client.show(reports.summary(report), "/summary");
  }

  @Override
  public void orderSettled(Receipt receipt) {
    client.send(PortfolioFormatter.receipt(receipt));
  }
}
