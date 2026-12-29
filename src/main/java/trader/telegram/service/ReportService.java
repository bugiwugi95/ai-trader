package trader.telegram.service;

import static trader.telegram.mapper.Ui.*;

import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.portfolio.repository.PortfolioRepository;
import trader.portfolio.repository.ReportRepository;
import trader.shadow.repository.AgentMemory;
import trader.telegram.mapper.AiFormatter;
import trader.telegram.mapper.CycleFormatter;
import trader.telegram.mapper.StatusFormatter;
import trader.trading.repository.CycleRepository;
import trader.trading.scheduler.TradingScheduler;

@Service
public record ReportService(
    TradingProperties properties,
    PortfolioRepository portfolios,
    ReportRepository queries,
    CycleRepository cycles,
    TradingScheduler scheduler,
    DecisionRepository decisions,
    AgentMemory memory,
    @org.springframework.beans.factory.annotation.Value("${agent.multi-paper:false}")
        boolean multiPaper,
    PortfolioReportService portfolioReports) {
  public boolean notificationsEnabled() {
    return cycles.notificationsEnabled();
  }

  private String state() {
    return StatusFormatter.state(
        properties.offlineDemo() || portfolios.running(), scheduler.busy());
  }

  public String answer(String command) {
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
                    queries.pending())
                + (command.equals("/stop") && !properties.demo()
                    ? "\nЗащита открытых Paper-позиций остаётся включённой при наличии свежих котировок."
                    : "");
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
        case "/agents" -> agents() + budgets(decisions.budgets());
        case "/tokens" -> {
          var last = cycles.latest();
          var usage = decisions.budgets();
          yield AiFormatter.tokens(
                  queries.usage(),
                  last.map(r -> queries.calls(r.startedAt())).orElse(List.of()),
                  usage.stream().mapToLong(DecisionRepository.BudgetUsage::charged).sum(),
                  properties.totalLimit(),
                  last.isPresent())
              + budgets(usage);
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

  private boolean managed() {
    return !properties.demo()
        && properties.markets().contains(Market.STOCK)
        && portfolios.managedPosition(properties.id(Market.STOCK, Mode.MULTI_AGENT));
  }

  private String agents() {
    boolean configured =
        properties.modes().contains(Mode.MULTI_AGENT)
            && properties.markets().contains(Market.STOCK);
    var mode = multiPaper ? "Paper" : "Shadow";
    var result =
        "MULTI_AGENT · "
            + mode
            + " "
            + (!properties.demo() && configured && portfolios.running() ? "включён" : "выключен")
            + "\n"
            + memory.status();
    boolean protectedPosition = managed();
    if (protectedPosition)
      result += "\nОткрытая позиция Paper под защитой Java при свежих котировках";
    if (configured || protectedPosition) {
      var p = portfolios.load(properties.id(Market.STOCK, Mode.MULTI_AGENT));
      if (multiPaper
          && p.qty().signum() == 0
          && !memory.hasWindow(
              java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow")).getHour()))
        result += "\nНет допущенного интервала на текущий час МСК";
      result +=
          "\n"
              + p.positionSide()
              + " · "
              + quantity(p.qty())
              + " акций · вход "
              + amount(p.entry())
              + "\nКапитал "
              + amount(p.equity())
              + " · свободно "
              + amount(p.cash())
              + "\nОбеспечение "
              + amount(p.collateral())
              + " · долг "
              + amount(p.liability())
              + "\nPnL открытый "
              + signed(p.unrealized())
              + " · закрытый "
              + signed(p.realized());
    }
    for (var test : memory.previousTests())
      result +=
          "\n"
              + test.get("strategy_id")
              + " "
              + test.get("phase")
              + " · "
              + test.get("profit")
              + " ₽";
    return result;
  }

  private String budgets(List<DecisionRepository.BudgetUsage> usage) {
    var out = new StringBuilder("\nЛокальные бюджеты с резервами. Остаток аккаунта неизвестен.");
    for (var purpose : Purpose.values()) {
      out.append(purpose == Purpose.TRADING ? "\nТорговля" : "\nИсследования");
      for (var model : Model.values()) {
        var row =
            usage.stream()
                .filter(u -> u.purpose() == purpose && u.model().equals(model.id))
                .findFirst()
                .orElse(new DecisionRepository.BudgetUsage(model.id, purpose, 0, 0));
        long spent = row.charged();
        long limit = properties.tokenLimit(model, purpose);
        out.append("\n")
            .append(model)
            .append(" · ")
            .append(count(spent))
            .append(" / ")
            .append(count(limit))
            .append(" · осталось ")
            .append(count(Math.max(0, limit - spent)));
        if (row.unknown() > 0) out.append(" · резерв ").append(count(row.unknown()));
      }
    }
    return out.toString();
  }

  private String settings() {
    return "⚙️ <b>Настройки</b>\nСбербанк · "
        + portfolioReports.mode()
        + (!properties.demo() && properties.markets().equals(Set.of(Market.STOCK))
            ? "\nАнализ SBER по закрытию 15-минутной свечи"
            : "\nИнтервал анализа: " + properties.minutes() + " мин")
        + "\nВремя: Самара\nСводки: "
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
