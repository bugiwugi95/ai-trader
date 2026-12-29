package trader.telegram.service;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Market;
import trader.portfolio.repository.PortfolioRepository;
import trader.portfolio.repository.ReportRepository;
import trader.telegram.mapper.AiFormatter;
import trader.telegram.mapper.CycleFormatter;
import trader.telegram.mapper.PortfolioFormatter;
import trader.trading.dto.CycleReport;

@Service
record PortfolioReportService(
    TradingProperties properties, PortfolioRepository portfolios, ReportRepository queries) {
  String mode() {
    return properties.demo()
        ? "демонстрация"
        : properties.stockSandbox() ? "песочница" : "виртуальная торговля";
  }

  private List<String> ids() {
    return properties.modes().stream()
        .sorted()
        .map(mode -> properties.id(Market.STOCK, mode))
        .toList();
  }

  String portfolios(boolean returns) {
    var out = new StringBuilder(returns ? "💰 <b>Доходность</b>" : "💼 <b>Портфели</b>");
    out.append("\nСбербанк · ").append(mode());
    for (String id : ids()) {
      var p = portfolios.load(id);
      var stats = queries.stats(id);
      out.append("\n\n")
          .append(
              returns
                  ? PortfolioFormatter.returns(id, p, stats)
                  : PortfolioFormatter.portfolio(id, p, stats));
    }
    return out.toString();
  }

  String summary(CycleReport report) {
    BigDecimal profit = BigDecimal.ZERO;
    for (String id : ids())
      profit = profit.add(PortfolioFormatter.today(portfolios.load(id), queries.stats(id)));
    return CycleFormatter.summary(
        report, mode(), profit, AiFormatter.spent(queries.calls(report.startedAt())));
  }

  String trades() {
    var rows = queries.trades().stream().map(PortfolioFormatter::trade).toList();
    return "📈 <b>Сделки · Сбербанк</b>\n"
        + mode()
        + " · время Самары\n\n"
        + (rows.isEmpty() ? "Сделок пока нет." : String.join("\n\n", rows));
  }
}
