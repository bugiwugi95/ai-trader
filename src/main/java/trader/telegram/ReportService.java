package trader.telegram;

import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.portfolio.*;
import trader.portfolio.repository.ReportRepository;

@Service
record ReportService(
    TradingProperties properties, PortfolioRepository portfolios, ReportRepository queries) {
  private String rows(List<String> list) {
    return list.isEmpty() ? "Пока нет данных" : String.join("\n", list);
  }

  String answer(String command) {
    String prefix =
        properties.demo() ? "ДЕМО · синтетические данные\n" : "Эксперимент · без реальных заявок\n";
    return prefix
        + switch (command) {
          case "/stop", "/run", "/status" ->
              (portfolios.running()
                      ? "Запущен, анализ по расписанию"
                      : "Остановлен, позиции не закрываются")
                  + "\nЗаявок на сверке: "
                  + queries.pending();
          case "/portfolio", "/report" -> summary(command.equals("/report"));
          case "/trades" -> rows(queries.trades());
          case "/analysis" -> rows(queries.analysis());
          case "/models" -> rows(queries.models());
          case "/tokens" ->
              rows(queries.tokens())
                  + "\nЛимит в день "
                  + properties.dailyTokens()
                  + ". Резерв без данных — 1536 за вызов.";
          case "/settings" ->
              ("Интервал %d мин, RSI %d, EMA %d/%d, MACD %d\n"
                      + "Позиция %.1f%%, дневной убыток %.1f%%, просадка %.1f%%, стоп %.1f%%, цель"
                      + " %.1f%%\n"
                      + "Модель %s, каскад до %d вызовов. Изменения через конфигурацию.")
                  .formatted(
                      properties.minutes(),
                      properties.rsi(),
                      properties.fast(),
                      properties.slow(),
                      properties.signal(),
                      100 * properties.position(),
                      100 * properties.dailyLoss(),
                      100 * properties.drawdown(),
                      100 * properties.stopLoss(),
                      100 * properties.takeProfit(),
                      properties.single().id,
                      properties.calls());
          default -> "AI Trader · главное меню\nВыберите действие";
        };
  }

  String summary(boolean report) {
    var out = new StringBuilder();
    for (var m : properties.markets())
      for (var mode : properties.modes()) {
        String id = properties.id(m, mode);
        Portfolio portfolio = portfolios.load(id);
        out.append(id).append(" · %.2f %s".formatted(portfolio.equity(), m.currency()));
        out.append(
                report
                    ? " · с начала %+.2f%%, за день %+.2f%%, от пика %+.2f%%"
                        .formatted(
                            portfolio.change(portfolio.initial()),
                            portfolio.change(portfolio.opening()),
                            portfolio.change(portfolio.peak()))
                    : " · доступно %.2f, позиция %.8f, вход %.2f, цена %.2f"
                        .formatted(
                            portfolio.cash(), portfolio.qty(), portfolio.entry(), portfolio.mark()))
            .append("\n");
      }
    return out.toString();
  }
}
