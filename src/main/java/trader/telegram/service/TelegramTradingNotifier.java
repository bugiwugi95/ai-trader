package trader.telegram.service;

import org.springframework.stereotype.Component;
import trader.telegram.client.TelegramClient;
import trader.telegram.mapper.PortfolioFormatter;
import trader.trading.dto.CycleReport;
import trader.trading.event.TradingNotifier;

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
