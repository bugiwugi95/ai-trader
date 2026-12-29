package trader.telegram.service;

import static trader.telegram.mapper.Ui.*;

import java.util.*;
import java.time.*;
import trader.market.client.SberMarket;
import trader.shadow.repository.ShadowPlanRepository;
import trader.trading.dto.CycleReport;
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
    ShadowPlanRepository plans,
    SberMarket market,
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
        case "/run", "/stop", "/status" -> status()
            + (command.equals("/stop") && !properties.demo()
                ? "\nЗащита Paper остаётся включённой при свежих котировках." : "");
        case "/portfolio", "/report" -> portfolioReports.portfolios(command.equals("/report"));
        case "/trades" -> portfolioReports.trades();
        case "/analysis" -> analysis();
        case "/models" -> roles(true);
        case "/agents" -> agents();
        case "/tokens" -> AiFormatter.tokens(queries.usage(), decisions.budgets(), properties);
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

  private boolean configured() {
    return properties.modes().contains(Mode.MULTI_AGENT)
        && properties.markets().contains(Market.STOCK);
  }

  private boolean enabled() {
    return configured() && !properties.demo() && portfolios.running() && portfolios.ownsEngine();
  }

  private String system() {
    return "Мультиагентная система · " + (portfolioReports.multiPaper() ? "Paper" : "Shadow")
        + (enabled() ? " включён" : " выключен");
  }

  private String price() {
    if (properties.demo()) return "";
    return market.freshQuote(Instant.now())
        .map(q -> "\nСбербанк " + number(q.price(), 2) + " ₽ · " + date(q.at()) + " Самары")
        .orElse("\nНет свежей цены или сессия закрыта");
  }

  private Optional<CycleReport> ordinary(Optional<CycleReport> report) {
    return report.map(portfolioReports::ordinary).filter(r -> !r.results().isEmpty());
  }

  private Instant next() {
    var next = scheduler.next();
    return next != null && next.isAfter(Instant.now()) ? next : null;
  }

  private String status() {
    var status = StatusFormatter.format(state(), portfolioReports.mode(), ordinary(cycles.latest()),
        ordinary(cycles.successful()), next(), queries.lastContact(), properties.demo(),
        scheduler.failure(), queries.pending());
    var algo = !properties.modes().contains(Mode.ALGO) ? "отключён"
        : properties.offlineDemo() || portfolios.running() ? "включён" : "остановлен";
    var out = new StringBuilder(status).append(price()).append("\nОбычный алгоритм · ")
        .append(algo).append("\n").append(system());
    if (enabled()) {
      var rows = memory.latestRoles();
      out.append("\n").append(AiFormatter.result(AgentRole.OBSERVER, rows, false));
      for (var r : rows)
        if (r.role() != AgentRole.OBSERVER && r.current() && "REJECTED".equals(r.trust()))
          out.append("\n").append(AiFormatter.result(r.role(), rows, false));
    }
    return out + portfolioReports.warnings();
  }

  private String analysis() {
    var text = ordinary(cycles.latest())
        .map(r -> CycleFormatter.analysis(r, next()))
        .orElse("🔍 Анализ рынка · нет данных алгоритма") + price();
    if (!configured() || properties.demo()) return text;
    return text + "\n\n" + AiFormatter.result(AgentRole.OBSERVER, memory.latestRoles(), true)
        + "\n" + AiFormatter.plan(plans.latest());
  }

  private static final List<AgentRole> ROLES = List.of(AgentRole.OBSERVER, AgentRole.TRADER,
      AgentRole.REVIEWER, AgentRole.RESEARCHER);

  private String roles(boolean detail) {
    var out = new StringBuilder(detail ? "🤖 <b>Решения ИИ</b>\n" : "");
    out.append(system()).append(" · Самара");
    var rows = properties.demo() ? List.<AgentMemory.LastResult>of() : memory.latestRoles();
    for (var role : ROLES)
      out.append(detail ? "\n\n" : "\n").append(AiFormatter.result(role, rows, detail));
    if (detail && !properties.demo()) out.append(AiFormatter.tests(memory.previousTests()));
    return out.toString();
  }

  private String agents() {
    String text = roles(false);
    if (properties.demo()) return text + "\nВ демонстрации агенты не запускаются.";
    var plan = plans.latest();
    text += "\n\n" + AiFormatter.plan(plan) + "\n" + AiFormatter.tests(memory.previousTests());
    if (portfolios.managedPosition(properties.id(Market.STOCK, Mode.MULTI_AGENT)))
      text += "\nОткрытая позиция Paper под защитой Java при свежих котировках";
    if (!portfolioReports.multiPaper()) return text + "\nShadow · новые сделки Paper запрещены.";
    if (!enabled()) return text + "\nИсполнение остановлено.";
    if (market.freshQuote(Instant.now()).isEmpty()) return text + price();
    if (memory.observation().isEmpty()) return text + "\nНет свежего наблюдения для нового плана.";
    if (portfolios.load(properties.id(Market.STOCK, Mode.MULTI_AGENT)).qty().signum() == 0
        && !memory.hasWindow(ZonedDateTime.now(ZoneId.of("Europe/Moscow")).getHour()))
      return text + "\nНет допущенного интервала на текущий час МСК.";
    return text + "\nPaper · нужны подтверждения исследований, одобрение и проверка риска Java.";
  }

  private String settings() {
    return "⚙️ <b>Настройки</b>\nСбербанк · "
        + portfolioReports.mode()
        + (properties.modes().contains(Mode.ALGO) ? "\nОбычный алгоритм · Java" : "\nОбычный алгоритм отключён")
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
        + "\nСтоп-лосс "
        + number(properties.stopLoss() * 100, 1)
        + "% · цель "
        + number(properties.takeProfit() * 100, 1)
        + "%"
        + "\n\n" + system()
        + "\n" + String.join("\n", ROLES.stream().map(AiFormatter::role).toList())
        + "\nJava · исполнение и контроль риска"
        + "\nНаблюдения по событиям от 30 с, контроль каждые 5 мин."
        + "\nПлан каждые 3 мин при отсутствии активного или по событию. Проверка при создании."
        + "\nИсследования раз в час. Контроль условий каждую секунду."
        + (properties.modes().contains(Mode.SINGLE) ? "\nОдна модель · " + model(properties.single().id) : "")
        + (properties.modes().contains(Mode.CASCADE) ? "\nКаскад · до " + properties.calls() + " запросов" : "")
        + "\n\nУведомления о сделках приходят отдельно от сводок.";
  }
}
