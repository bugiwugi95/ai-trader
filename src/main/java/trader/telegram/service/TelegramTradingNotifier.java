package trader.telegram.service;

import org.springframework.stereotype.Component;
import trader.telegram.client.TelegramClient;
import trader.telegram.mapper.PortfolioFormatter;
import trader.trading.dto.CycleReport;
import trader.trading.event.TradingNotifier;

@Component
public final class TelegramTradingNotifier implements TradingNotifier {
  private final TelegramClient client;
  private final PortfolioReportService reports;
  private trader.shadow.model.TradingPlan.Decision lastPlan;
  private final java.util.Set<String> errors = java.util.concurrent.ConcurrentHashMap.newKeySet();

  public TelegramTradingNotifier(TelegramClient client, PortfolioReportService reports) {
    this.client = client;
    this.reports = reports;
  }

  @Override
  public synchronized void planActivated(trader.shadow.model.TradingPlan plan) {
    if (plan.decision().equals(lastPlan)) return;
    lastPlan = plan.decision();
    errors.remove("ИИ");
    client.send("Новый план · Сбербанк\n" + trader.telegram.mapper.Ui.plan(plan));
  }

  @Override
  public void critical(String system) {
    if (errors.add(system))
      client.send("⚠️ " + system + " · ошибка мешает торговле. Проверьте состояние системы.");
  }

  @Override
  public void cycleCompleted(CycleReport report) {
    if (report.results().stream().anyMatch(r -> r.error() && trader.telegram.mapper.Ui.isAlgo(r.portfolio())))
      critical("Алгоритм");
    else errors.remove("Алгоритм");
  }

  @Override
  public synchronized void orderSettled(Receipt receipt) {
    if (receipt.fill().qty() <= 0) return;
    if (receipt.id().endsWith(" MULTI_AGENT")) lastPlan = null;
    else if (!trader.telegram.mapper.Ui.isAlgo(receipt.id())) return;
    var entry = receipt.profit() == null ? null : reports.queries().entryPrice(receipt.id(),
        receipt.side() == trader.config.TradingProperties.Side.BUY
            ? trader.config.TradingProperties.Side.SELL : trader.config.TradingProperties.Side.BUY);
    client.send(PortfolioFormatter.receipt(receipt, entry));
  }
}
