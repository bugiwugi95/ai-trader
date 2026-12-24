package trader.telegram;

import java.util.*;
import org.springframework.stereotype.Service;
import trader.ai.AiDecisionService;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.portfolio.*;
import trader.portfolio.repository.ReportRepository;
import trader.trading.TradingScheduler;
import trader.trading.repository.CycleRepository;

@Service
record ReportService(
    TradingProperties properties,
    PortfolioRepository portfolios,
    ReportRepository queries,
    CycleRepository cycles,
    TradingScheduler scheduler,
    DecisionRepository decisions) {
  boolean notificationsEnabled() {
    return cycles.notificationsEnabled();
  }

  private String rows(List<String> list) {
    return list.isEmpty() ? "Пока нет данных" : String.join("\n", list);
  }

  String answer(String command) {
    String prefix =
        properties.demo()
            ? "ДЕМО · синтетические данные\n"
            : String.join(", ", new TreeSet<>(properties.experiments()))
                + " · без реальных заявок\n";
    return prefix
        + switch (command) {
          case "/stop", "/run", "/status" -> status();
          case "/portfolio", "/report" -> summary(command.equals("/report"));
          case "/trades" -> rows(queries.trades());
          case "/analysis" ->
              cycles
                  .latest()
                  .map(report -> CycleFormatter.format(report, scheduler.next()))
                  .orElse("Пока нет данных");
          case "/models" -> rows(queries.models());
          case "/tokens" ->
              rows(queries.tokens())
                  + "\nОбщий расход за день с резервами: "
                  + decisions.used(AiDecisionService.RESERVE)
                  + " / "
                  + properties.dailyTokens()
                  + ". Резерв без данных — "
                  + AiDecisionService.RESERVE
                  + " за вызов.";
          case "/settings", "/summaries_on", "/summaries_off" ->
              "Сводки: "
                  + (notificationsEnabled() ? "включены" : "отключены")
                  + "\n"
                  + ("Интервал %d мин, RSI %d, EMA %d/%d, MACD %d\n"
                          + "Позиция %.1f%%, дневной убыток %.1f%%, просадка %.1f%%, стоп %.1f%%,"
                          + " цель %.1f%%\n"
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

  private String status() {
    var last = cycles.latest();
    String state =
        scheduler.busy()
            ? "Выполняется анализ"
            : properties.offlineDemo() || portfolios.running()
                ? "Запущен"
                : "Остановлен, позиции не закрываются";
    String failure = scheduler.failure();
    if (failure == null)
      failure =
          last.isEmpty() ? "нет данных" : last.get().hasErrors() ? "есть, см. /analysis" : "нет";
    return state
        + "\nПоследний анализ: "
        + last.map(r -> CycleFormatter.time(r.startedAt())).orElse("—")
        + "\nСледующий анализ: "
        + CycleFormatter.time(scheduler.next())
        + "\nОшибки: "
        + failure
        + "\nЗаявок на сверке: "
        + queries.pending();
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
