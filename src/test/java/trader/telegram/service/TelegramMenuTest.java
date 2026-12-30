package trader.telegram.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import trader.ai.repository.DecisionRepository;
import trader.ai.model.TokenBudget;
import trader.config.TradingProperties;
import trader.config.TradingProperties.Side;
import trader.market.model.TechnicalIndicators;
import trader.portfolio.repository.PortfolioRepository;
import trader.telegram.client.TelegramNavigation;
import trader.telegram.mapper.Ui;
import trader.telegram.repository.TelegramUpdateRepository;
import trader.trading.dto.CycleReport;
import trader.trading.repository.CycleRepository;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class TelegramMenuTest {
  @MockitoBean TradingScheduler backgroundScheduler;
  @Autowired ReportService reports;

  @Test
  void allCommands() {
    assertTrue(reports.answer("/agents").contains("Shadow выключен"));
    assertTrue(reports.answer("/experience").contains("10 новых"));
    assertTrue(new TelegramNavigation().keyboard("/trades").toString().contains("/experience"));
    for (String cmd : TelegramNavigation.MENU) assertFalse(reports.answer(cmd).isBlank());
  }

  @Autowired TelegramCommandService commands;
  @Autowired CycleRepository cycles;
  @Test
  void ownerCanEditEveryLimitAndOnlyConfirmOnce() {
    long n = commands.offset();
    var nav = new TelegramNavigation();
    assertTrue(nav.keyboard("/settings").toString().contains("/budgets"));
    for (var b : TokenBudget.values()) {
      var key = "/edit_" + b.name();
      assertTrue(nav.keyboard("/budgets").toString().contains(key));
      assertNull(commands.dispatch(++n, false, key, true));
      assertNull(updates.edit());
      assertEquals("/input", commands.dispatch(++n, true, key, true));
      for (var invalid : List.of("-1", "1.5", "1e9", "9223372036854775808", ""))
        assertEquals("/invalid", commands.dispatch(++n, true, invalid, false));
      assertEquals("/budgets", commands.dispatch(++n, true, "/cancel", true));
      assertNull(updates.edit());
      commands.dispatch(++n, true, key, true);
      long value = 3000 + b.ordinal();
      String screen = commands.dispatch(++n, true, Long.toString(value), false);
      String save = "/save_" + n;
      assertTrue(nav.keyboard(screen).toString().contains(save));
      assertTrue(reports.answer(screen).contains("0 → " + Ui.count(value)));
      assertNull(commands.dispatch(++n, false, save, true));
      assertFalse(decisions.limits().containsKey(b));
      assertEquals("/saved", commands.dispatch(++n, true, save, true));
      assertEquals("/expired", commands.dispatch(++n, true, save, true));
      assertEquals(value, new DecisionRepository(db).limits().get(b));
      assertTrue(reports.answer("/budgets").contains(Ui.count(value)));
    }
  }

  private void set(TokenBudget b, long amount) {
    long n = commands.offset();
    commands.dispatch(++n, true, "/edit_" + b.name(), true);
    commands.dispatch(++n, true, Long.toString(amount), false);
    assertEquals("/saved", commands.dispatch(n + 1, true, "/save_" + n, true));
  }

  @Test
  void changesPreserveCostsAndMoscowDayBoundary() {
    var purpose = TradingProperties.Purpose.TRADING;
    var model = TradingProperties.Model.LITE.id;
    for (String old : List.of("TOTAL", "TRADING", "RESEARCH")) {
      assertFalse(new TelegramNavigation().keyboard("/budgets").toString().contains("/edit_" + old));
      assertEquals("/budgets", commands.dispatch(commands.offset()+1, true, "/edit_" + old, true));
    }
    set(TokenBudget.LITE, 2000);
    var first = decisions.reserve(null, model, null, purpose, 0, 1600, null).orElseThrow();
    decisions.tokens(first, 400);
    var pending = decisions.reserve(null, model, null, purpose, 0, 1600, null).orElseThrow();
    assertTrue(decisions.reserve(null, model, null, purpose, 0, 1, null).isEmpty());
    set(TokenBudget.LITE, 0);
    assertTrue(decisions.reserve(null, model, null, purpose, 5000, 1, null).isEmpty());
    assertEquals(2000, decisions.used(model, purpose));
    decisions.tokens(pending, 100);
    set(TokenBudget.LITE, 100);
    assertTrue(decisions.reserve(null, model, null, purpose, 0, 1, null).isEmpty());
    db.update("""
        update decisions set accounted_at=date_trunc('day',now(),'Europe/Moscow')-interval '1 second'
        where id in (?,?)
        """, first, pending);
    assertEquals(0, decisions.used(model, purpose));
    assertEquals(100L, decisions.limits().get(TokenBudget.LITE));
    assertEquals(500L, db.queryForObject("select sum(tokens) from decisions where id in (?,?)",
        Long.class, first, pending));
  }

  @Test
  void systemsAreIndependentAndStopFencesOldWork() {
    long n = commands.offset();
    commands.dispatch(++n, true, "/stop", true);
    assertTrue(portfolios.halted());
    assertFalse(portfolios.shadowRunning());
    assertTrue(portfolios.algoDisabled());
    assertNull(commands.dispatch(++n, false, "/run", true));
    assertTrue(portfolios.halted());
    var keyboard = new TelegramNavigation().keyboard("/settings").toString();
    assertTrue(keyboard.contains("MULTI_AGENT ▶") && keyboard.contains("/shadow_on"));
    commands.dispatch(++n, true, "/shadow_on", true);
    assertTrue(portfolios.shadowRunning());
    assertTrue(portfolios.algoDisabled());
    commands.dispatch(++n, true, "/algo_on", true);
    commands.dispatch(++n, true, "/shadow_off", true);
    assertFalse(portfolios.shadowRunning());
    assertFalse(portfolios.algoDisabled());
    assertTrue(portfolios.running());
    commands.dispatch(++n, true, "/algo_off", true);
    assertFalse(portfolios.running());
    commands.dispatch(++n, true, "/run", true);
    assertTrue(portfolios.shadowRunning());
    assertFalse(portfolios.algoDisabled());
    assertFalse(db.queryForObject("select multi_paper from settings", Boolean.class));
    var id = reports.properties().id(TradingProperties.Market.STOCK, TradingProperties.Mode.ALGO);
    var before = portfolios.load(id);
    commands.dispatch(++n, true, "/stop", true);
    assertThrows(IllegalStateException.class, () -> portfolios.claim(id, before, true));
  }


  @Test
  void settingsRespectAuthorizationAndDuplicateUpdates() {
    long next = commands.offset() + 1;
    assertFalse(commands.accept(next, false, "/summaries_off"));
    assertTrue(cycles.notificationsEnabled());
    assertTrue(commands.accept(next + 1, true, "/summaries_off"));
    assertFalse(commands.accept(next + 1, true, "/summaries_on"));
    assertFalse(cycles.notificationsEnabled());
    assertFalse(reports.answer("/settings").contains("Сводки"));
    assertTrue(commands.accept(next + 2, true, "/summaries_on"));
    assertTrue(cycles.notificationsEnabled());
  }

  @Test
  void showsOnlyActiveStrategiesWithoutOrders() {
    var indicators = new TechnicalIndicators(281, 40, 290, 295, -5, -2, Side.SELL);
    var results =
        List.of("Алго", "GigaChat-2-Pro", "Каскад").stream()
            .map(
                name ->
                    new CycleReport.Result(
                        "ДЕМО SBER " + name,
                        "SBER",
                        "₽",
                        1L,
                        indicators,
                        Side.SELL,
                        "Сигнал подтверждён",
                        "Нет позиции для продажи",
                        null,
                        false))
            .toList();
    var now = Instant.now();
    cycles.save(new CycleReport(now, now.plusSeconds(900), results, false));
    String message = reports.answer("/analysis");
    for (String text :
        List.of(
            "Обычный алгоритм",
            "Нет акций для продажи",
            "Продать",
            "RSI",
            "EMA",
            "MACD")) assertTrue(message.contains(text));
    assertFalse(message.contains("Каскад"));
    assertFalse(message.contains("GigaChat Pro"));
    assertTrue(reports.answer("/status").contains("Алгоритм"));
  }

  @Autowired TelegramUpdateRepository updates;

  @Test
  void runButtonSchedulesOncePerAuthorizedUpdate() {
    var scheduler = mock(TradingScheduler.class);
    var handler = new TelegramCommandService(updates, scheduler);
    long next = handler.offset() + 1;
    assertFalse(handler.accept(next, false, "/run"));
    verifyNoInteractions(scheduler);
    assertTrue(handler.accept(next + 1, true, "/run"));
    assertFalse(handler.accept(next + 1, true, "/run"));
    verify(scheduler).start();
    assertTrue(handler.accept(next + 2, true, "/stop"));
    verify(scheduler).stop();
    verifyNoMoreInteractions(scheduler);
  }

  @Autowired JdbcTemplate db;
  @Autowired DecisionRepository decisions;
  @Autowired PortfolioRepository portfolios;

  @Test
  void separateExperimentsShareOneBudget() {
    long before = decisions.used();
    String demo = "ДЕМО SBER Тест";
    String paper = "Вирт SBER Другой";
    for (String id : List.of(demo, paper)) {
      portfolios.init(id, 100000);
      var order = UUID.randomUUID();
      db.update("insert into orders values(?,?,?,?,?,'FILLED',now())", order, id, 1, "BUY", 10);
      db.update("insert into trades values(?,now(),?,?,?)", order, 10, 300, 3);
    }
    long virtual =
        decisions.start(paper, "PaperOnly", null, TradingProperties.Purpose.TRADING, 1536, null);
    decisions.tokens(virtual, 264);
    decisions.reject(virtual, "Некорректный JSON");
    long synthetic =
        decisions.start(demo, "DemoOnly", null, TradingProperties.Purpose.TRADING, 1536, null);
    decisions.tokens(synthetic, 0);
    decisions.start(null, "Diagnostic", null, TradingProperties.Purpose.TRADING, 1536, null);
    assertEquals(before + 264 + 1536, decisions.used());
    assertEquals(
        "Отклонено: Некорректный JSON",
        db.queryForObject("select verdict from decisions where id=?", String.class, virtual));
    for (String command : List.of("/tokens")) {
      String text = reports.answer(command);
      assertTrue(text.contains("DemoOnly"));
      assertFalse(text.contains("PaperOnly"));
      assertFalse(text.contains("Diagnostic"));
    }
    assertTrue(reports.answer("/tokens").contains("Исследования"));
    assertTrue(reports.answer("/tokens").contains("Ultra"));
    assertTrue(reports.answer("/tokens").contains("резерв " + Ui.count(1536)));
    assertTrue(reports.answer("/tokens").contains("Расход 264"));
    String trades = reports.answer("/trades");
    assertFalse(trades.contains("Тест"));
    assertFalse(trades.contains("Другой"));
    db.update(
        "insert into orders values(?,?,?,?,?,'PENDING',now())",
        UUID.randomUUID(),
        paper,
        2,
        "SELL",
        10);
    assertTrue(reports.answer("/status").contains("сверке: 0"));
  }

  @Test
  void latestIgnoresOtherExperimentIncludingItsErrors() {
    var demo =
        new CycleReport.Result(
            "ДЕМО SBER Алго",
            "SBER",
            "₽",
            1L,
            null,
            Side.HOLD,
            "demo-result",
            "Ожидание",
            null,
            false);
    var paper =
        new CycleReport.Result(
            "Вирт SBER Алго", "SBER", "₽", 2L, null, null, "paper-error", "Ошибка", null, true);
    cycles.save(new CycleReport(Instant.now(), null, List.of(paper, demo), true));
    cycles.save(new CycleReport(Instant.now(), null, List.of(paper), true));
    var latest = cycles.latest().orElseThrow();
    assertEquals(List.of(demo), latest.results());
    assertFalse(latest.hasErrors());
    assertFalse(reports.answer("/analysis").contains("paper-error"));
  }

  @Test
  void historicalCallsAreNotAgentResults() {
    var name = "ДЕМО SBER Каскад";
    portfolios.init(name, 100000);
    var start = Instant.now().minusMillis(150);
    long key =
        decisions.start(name, "GigaChat-2", null, TradingProperties.Purpose.TRADING, 1536, null);
    decisions.tokens(key, 264);
    db.update(
        "update decisions set at_time=? where id=?",
        java.sql.Timestamp.from(start.plusMillis(50)),
        key);
    long stale =
        decisions.start(
            name, "GigaChat-2-Pro", null, TradingProperties.Purpose.TRADING, 1536, null);
    db.update(
        "update decisions set at_time=? where id=?",
        java.sql.Timestamp.from(start.minusSeconds(1)),
        stale);
    var result =
        new CycleReport.Result(
            name, "SBER", "₽", 1L, null, Side.HOLD, "Демонстрация", "Ожидание", null, false);
    cycles.save(new CycleReport(start, start.plusSeconds(900), List.of(result), false));
    assertTrue(reports.answer("/tokens").contains("GigaChat Lite · 264"));
    var models = reports.answer("/models");
    for (var role : List.of("Наблюдатель · Lite", "Трейдер · Max", "Аналитик · Ultra", "Исследователь · Pro"))
      assertTrue(models.contains(role));
    assertTrue(models.contains("Ожидает первого анализа"));
    assertFalse(models.contains("Каскад"));
    assertFalse(models.contains("MULTI_AGENT"));
    cycles.save(new CycleReport(Instant.now(), null, List.of(result), false));
    assertEquals(models, reports.answer("/models"));
  }
}
