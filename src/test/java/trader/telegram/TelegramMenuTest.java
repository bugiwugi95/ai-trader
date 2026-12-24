package trader.telegram;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import trader.config.TradingProperties.Side;
import trader.market.TechnicalIndicators;
import trader.telegram.repository.TelegramUpdateRepository;
import trader.trading.CycleReport;
import trader.trading.TradingScheduler;
import trader.trading.repository.CycleRepository;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class TelegramMenuTest {
  @Autowired ReportService reports;

  @Test
  void allCommands() {
    for (String cmd : TelegramBot.commands)
      assertTrue(reports.answer("/" + cmd).startsWith("ДЕМО"));
  }

  @Autowired TelegramCommandService commands;
  @Autowired CycleRepository cycles;

  @Test
  void settingsRespectAuthorizationAndDuplicateUpdates() {
    long next = commands.offset() + 1;
    assertFalse(commands.accept(next, false, "/summaries_off"));
    assertTrue(cycles.notificationsEnabled());
    assertTrue(commands.accept(next + 1, true, "/summaries_off"));
    assertFalse(commands.accept(next + 1, true, "/summaries_on"));
    assertFalse(cycles.notificationsEnabled());
    assertTrue(reports.answer("/settings").contains("отключены"));
    assertTrue(commands.accept(next + 2, true, "/summaries_on"));
    assertTrue(cycles.notificationsEnabled());
  }

  @Test
  void showsAllStrategiesWithoutOrders() {
    var indicators = new TechnicalIndicators(281, 40, 290, 295, -5, -2, Side.SELL);
    var results =
        List.of("Алго", "GigaChat-2-Pro", "Каскад").stream()
            .map(
                name ->
                    new CycleReport.Result(
                        name,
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
            "Алго",
            "GigaChat-2-Pro",
            "Каскад",
            "Нет позиции для продажи",
            "SELL",
            "RSI",
            "EMA",
            "MACD",
            "Следующий анализ")) assertTrue(message.contains(text));
    assertTrue(reports.answer("/status").contains(CycleFormatter.time(now)));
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
}
