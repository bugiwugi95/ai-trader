package trader.telegram.service;

import static trader.telegram.mapper.Ui.*;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.portfolio.repository.PortfolioRepository;
import trader.portfolio.repository.ReportRepository;
import trader.telegram.mapper.AiFormatter;
import trader.telegram.mapper.CycleFormatter;
import trader.telegram.mapper.PortfolioFormatter;
import trader.trading.dto.CycleReport;

@Service
record PortfolioReportService(
    TradingProperties properties, PortfolioRepository portfolios, ReportRepository queries,
    @Value("${agent.multi-paper:false}") boolean multiPaper) {
  String mode() {
    return properties.demo()
        ? "демонстрация"
        : properties.stockSandbox() ? "песочница" : "виртуальная торговля";
  }

  private List<String> ids() {
    return properties.modes().stream().sorted()
        .map(mode -> properties.id(Market.STOCK, mode)).toList();
  }

  private List<String> inactive() {
    var active = ids();
    var known = properties.maintenanceIds(Market.STOCK);
    known.put(properties.id(Market.STOCK, Mode.MULTI_AGENT), Mode.MULTI_AGENT);
    return portfolios.openOrPending().stream()
        .filter(id -> known.containsKey(id) && !active.contains(id)).toList();
  }

  String warnings() {
    var out = new StringBuilder();
    for (String id : inactive())
      out.append("\n⚠️ ").append(strategy(id)).append(" · отключено")
          .append(portfolios.load(id).qty().signum() > 0 ? " · открытая позиция" : "")
          .append(portfolios.pending(id).isPresent() ? " · заявка на сверке" : "");
    return out.toString();
  }

  String portfolios(boolean returns) {
    var out = new StringBuilder(returns ? "💰 <b>Доходность</b>" : "💼 <b>Портфели</b>");
    out.append("\nСбербанк · ").append(mode());
    var active = ids();
    var all = new ArrayList<>(active);
    all.addAll(inactive());
    for (String id : all) {
      var p = portfolios.load(id);
      var stats = queries.stats(id);
      out.append("\n\n");
      if (!active.contains(id)) out.append("⚠️ Стратегия отключена · позиция или заявка\n");
      if (id.equals(properties.id(Market.STOCK, Mode.MULTI_AGENT)))
        out.append(multiPaper ? "Paper\n" : "Shadow · наблюдения не входят в результат Paper\n");
      out.append(returns ? PortfolioFormatter.returns(id, p, stats)
          : PortfolioFormatter.portfolio(id, p, stats));
      if (returns && p.qty().signum() > 0) out.append(p.shorted() ? "\nОткрыт Short" : "\nОткрыт Long");
    }
    return out.toString();
  }

  CycleReport ordinary(CycleReport report) {
    var ids = ids();
    var results = report.results().stream().filter(r -> ids.contains(r.portfolio())
        && !r.portfolio().equals(properties.id(Market.STOCK, Mode.MULTI_AGENT))).toList();
    return new CycleReport(report.startedAt(), report.nextAt(), results,
        results.stream().anyMatch(CycleReport.Result::error));
  }

  String summary(CycleReport report) {
    var cycle = ordinary(report);
    BigDecimal profit = BigDecimal.ZERO;
    for (var id : cycle.results().stream().map(CycleReport.Result::portfolio).distinct().toList())
      profit = profit.add(PortfolioFormatter.today(portfolios.load(id), queries.stats(id)));
    return CycleFormatter.summary(cycle, mode(), profit,
        properties.modes().contains(Mode.SINGLE) || properties.modes().contains(Mode.CASCADE)
            ? AiFormatter.spent(queries.calls(report.startedAt())) : null);
  }

  String accounts(boolean trades) {
    var out = new StringBuilder();
    for (var mode : List.of(Mode.ALGO, Mode.MULTI_AGENT)) {
      var id = properties.id(Market.STOCK, mode);
      if (!properties.modes().contains(mode) && !portfolios.openOrPending().contains(id)) continue;
      var p = portfolios.load(id);
      out.append("\n\n").append(PortfolioFormatter.portfolio(id, p, queries.stats(id)));
      if (trades) {
        out.append("\nЗакрытые позиции · итог ").append(signed(p.realized()));
        for (var t : queries.trades(id)) out.append("\n\n").append(PortfolioFormatter.trade(t));
      }
    }
    return out.toString();
  }

  String trades() {
    return "📈 <b>Сделки · Сбербанк</b>\nПоследние операции · время Самары" + accounts(true);
  }
}
