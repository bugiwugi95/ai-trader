package trader.telegram;

import static trader.telegram.Ui.*;

import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import trader.ai.AiDecisionService;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.portfolio.*;
import trader.portfolio.repository.ReportRepository;
import trader.trading.*;
import trader.trading.repository.CycleRepository;

@Service
record ReportService(
    TradingProperties properties,
    PortfolioRepository portfolios,
    ReportRepository queries,
    CycleRepository cycles,
    TradingScheduler scheduler,
    DecisionRepository decisions,
    PortfolioReportService portfolioReports) {
  boolean notificationsEnabled() {
    return cycles.notificationsEnabled();
  }

  private String state() {
    return StatusFormatter.state(
        properties.offlineDemo() || portfolios.running(), scheduler.busy());
  }

  String answer(String command) {
    try {
      return switch (command) {
        case "/run", "/stop", "/status" ->
            StatusFormatter.format(
                state(),
                portfolioReports.mode(),
                cycles.latest(),
                cycles.successful(),
                scheduler.next(),
                queries.lastContact(),
                properties.demo(),
                scheduler.failure(),
                queries.pending());
        case "/portfolio", "/report" -> portfolioReports.portfolios(command.equals("/report"));
        case "/trades" -> portfolioReports.trades();
        case "/analysis" ->
            cycles
                .latest()
                .map(r -> CycleFormatter.analysis(r, scheduler.next()))
                .orElse("🔍 Анализ рынка\nПервого анализа ещё не было.");
        case "/models" ->
            cycles
                .lastWithModels()
                .or(cycles::latest)
                .map(
                    r ->
                        AiFormatter.decisions(
                            r,
                            queries.calls(r.startedAt()),
                            properties.confidence(),
                            properties.demo()))
                .orElse("🤖 Решения ИИ\nПервого анализа ещё не было.");
        case "/tokens" -> {
          var last = cycles.latest();
          yield AiFormatter.tokens(
              queries.usage(),
              last.map(r -> queries.calls(r.startedAt())).orElse(List.of()),
              decisions.used(AiDecisionService.RESERVE),
              properties.tokenLimit(),
              AiDecisionService.RESERVE,
              last.isPresent())
              + strategyUsage(TradingProperties.Mode.SINGLE)
              + strategyUsage(TradingProperties.Mode.CASCADE);
        }
        case "/settings", "/summaries_on", "/summaries_off" -> settings();
        default ->
            "📊 <b>AI Trader</b>\nСбербанк · "
                + portfolioReports.mode()
                + "\n"
                + state()
                + "\n\nВыберите раздел.";
      };
    } catch (DataAccessException e) {
      return "⚠️ База данных недоступна. Повторите запрос позже.";
    }
  }

  private String strategyUsage(TradingProperties.Mode mode) {
    int used = decisions.usedByStrategy(AiDecisionService.RESERVE, mode);
    int limit = properties.tokenLimit() / 2;
    return "\n" + mode + ": " + count(used) + " / " + count(limit)
        + (limit - used < AiDecisionService.RESERVE ? " · не хватает на запрос" : "");
  }

  private String settings() {
    return "⚙️ <b>Настройки</b>\nСбербанк · "
        + portfolioReports.mode()
        + "\nИнтервал анализа: "
        + properties.minutes()
        + " мин\nВремя: Самара\nСводки: "
        + (notificationsEnabled() ? "включены" : "отключены")
        + "\n\n<b>Ограничения</b>\nНа одну позицию: "
        + number(properties.position() * 100, 1)
        + "%\nДневной убыток: "
        + number(properties.dailyLoss() * 100, 1)
        + "%\nМаксимальное снижение капитала: "
        + number(properties.drawdown() * 100, 1)
        + "%"
        + "\nПродать при снижении на "
        + number(properties.stopLoss() * 100, 1)
        + "% или росте на "
        + number(properties.takeProfit() * 100, 1)
        + "%"
        + "\n\nМодель: "
        + model(properties.single().id)
        + "\nМинимальная уверенность ИИ: "
        + number(properties.confidence() * 100, 1)
        + "%\nЗапросов в каскаде: до "
        + properties.calls()
        + "\n\nУведомления о сделках приходят отдельно от сводок.";
  }
}
