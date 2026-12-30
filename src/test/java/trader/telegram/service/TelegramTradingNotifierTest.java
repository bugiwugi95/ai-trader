package trader.telegram.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import trader.config.TradingProperties.Side;
import trader.market.model.TechnicalIndicators;
import trader.portfolio.model.Portfolio.OrderFill;
import trader.portfolio.repository.ReportRepository.ModelCall;
import trader.telegram.client.TelegramNavigation;
import trader.telegram.mapper.AiFormatter;
import trader.telegram.mapper.CycleFormatter;
import trader.telegram.mapper.PortfolioFormatter;
import trader.telegram.mapper.StatusFormatter;
import trader.telegram.mapper.StrategyText;
import trader.telegram.mapper.Ui;
import trader.trading.dto.CycleReport;
import trader.trading.event.TradingNotifier.Receipt;

class TelegramTradingNotifierTest {
  private static final Instant AT = Instant.parse("2026-12-24T16:30:00Z");
  private static final String ID = "Вирт SBER Каскад";

  static CycleReport sample(String outcome, boolean error) {
    var d = new TechnicalIndicators(275.12, 30, 275, 276, -.2, -.1, Side.SELL);
    return new CycleReport(
        AT,
        AT.plusSeconds(900),
        List.of(
            new CycleReport.Result(
                ID, "SBER", "₽", 1L, d, Side.SELL, "Сигнал", outcome, null, error)),
        error);
  }

  @Test
  void receiptShowsActualSaleResult() {
    String message =
        PortfolioFormatter.receipt(
            new Receipt(
                ID,
                Side.SELL,
                new OrderFill(10, 300, 3),
                new BigDecimal("101250"),
                new BigDecimal("-12.30"),
                "Стоп-лосс"));
    for (String text :
        List.of(
            "Продажа", "Сбербанк", "101 250,00 ₽", "-12,30 ₽", "3 000,00 ₽", "3,00 ₽", "стоп-лосс"))
      assertTrue(message.contains(text), message);
    assertTrue(
        PortfolioFormatter.receipt(
                new Receipt(ID, Side.SELL, new OrderFill(0, 0, 0), BigDecimal.ZERO, null, ""))
            .contains("отменена"));
  }

  @Test
  void independentReasonSurvivesAlgoHoldAndIsEscaped() {
    var data = new TechnicalIndicators(300, 50, 300, 300, 0, 0, Side.HOLD);
    var result =
        new CycleReport.Result(
            ID,
            "SBER",
            "₽",
            1L,
            data,
            Side.BUY,
            "GigaChat-2: <рост> & импульс",
            "Недостаточно лимита или средств",
            null,
            false);
    var text = StrategyText.line(result);
    assertTrue(text.contains("Купить"));
    assertTrue(text.contains("&lt;рост&gt; &amp; импульс"));
    assertTrue(text.contains("Покупка заблокирована"));
  }

  @Test
  void compactSummary() {
    var report = sample("Нет позиции для продажи", false);
    String message = CycleFormatter.summary(report, "виртуальная торговля", BigDecimal.ZERO, "528");
    for (String s : List.of("20:30", "20:45", "275,12 ₽", "Нет акций", "Сделок: 0", "528"))
      assertTrue(message.contains(s));
    for (String s : List.of("SELL", "MACD", "RSI", "EMA", "Exception"))
      assertFalse(message.contains(s));
  }

  @Test
  void quietCyclesAndRepeatedErrorsAreSilent() {
    var client = mock(trader.telegram.client.TelegramClient.class);
    var notifier = new TelegramTradingNotifier(client, null);
    notifier.cycleCompleted(sample("Ожидание", false));
    notifier.cycleCompleted(sample("Ожидание", false));
    notifier.orderSettled(new Receipt(ID, Side.SELL, new OrderFill(0, 0, 0), BigDecimal.ZERO, null, ""));
    verifyNoInteractions(client);
    notifier.critical("ИИ");
    notifier.critical("ИИ");
    verify(client).send(contains("ошибка"));
  }

  @Test
  void navigation() {
    var nav = new TelegramNavigation();
    assertEquals(List.of("/status", "/analysis", "/trades", "/settings"), TelegramNavigation.MENU);
    assertEquals(2, nav.keyboard("/start").get("inline_keyboard").size());
    for (String page : TelegramNavigation.MENU) {
      var rows = nav.keyboard(page).get("inline_keyboard");
      assertEquals("/start", rows.getLast().getFirst().get("callback_data"));
    }
    assertFalse(nav.keyboard("/summary").toString().contains("/models"));
  }

  @Test
  void idleStates() {
    assertEquals("Нет новой свечи", sample("Свеча уже обработана", false).waitingReason());
    assertEquals("Рынок закрыт", sample("Рынок закрыт", false).waitingReason());
    assertEquals("", sample("Нет новой свечи", true).waitingReason());
    assertTrue(StatusFormatter.state(false, true).contains("остановлена"));
  }

  @Test
  void cascadeAndEscaping() {
    var report = sample("Нет позиции для продажи", false);
    var calls =
        List.of(
            new ModelCall(ID, "GigaChat-2", "SELL", "<рост> & спад", 0.7, false, 264, ""),
            new ModelCall(ID, "GigaChat-2-Pro", "SELL", "Причина", 0.9, false, 272, ""));
    String text = AiFormatter.decisions(report, calls, .75, false);
    assertTrue(text.contains("&lt;рост&gt; &amp; спад"));
    assertTrue(text.contains("ниже 75,0%"));
    assertTrue(text.contains("Нет акций"));
    assertEquals("536", AiFormatter.spent(calls));
    assertTrue(text.indexOf("Lite") < text.indexOf("Pro"));
  }

  @Test
  void respectsMessageSize() {
    var pages = Ui.pages(("&amp;".repeat(500) + "\n").repeat(4));
    assertEquals(4, pages.size());
    assertTrue(pages.stream().allMatch(p -> p.length() <= 4096));
  }

  @Test
  void userFacingStates() {
    for (String reason :
        List.of(
            "Лимит токенов",
            "Ошибка API GigaChat",
            "Некорректный ответ ИИ: IllegalArgumentException")) {
      var result =
          new CycleReport.Result(
              ID,
              "SBER",
              "₽",
              1L,
              sample("Ожидание", false).results().getFirst().indicators(),
              null,
              reason,
              "Без подтверждения",
              null,
              true);
      String text = StatusFormatter.describe(new CycleReport(AT, null, List.of(result), true));
      assertFalse(text.contains("Exception"));
      assertTrue(
          text.contains(
              switch (reason) {
                case "Лимит токенов" -> "лимит токенов";
                case "Ошибка API GigaChat" -> "GigaChat";
                default -> "не прошёл проверку";
              }));
    }
    assertTrue(
        StatusFormatter.describe(sample("Недостаточно лимита или средств", false))
            .contains("ограничение риска"));
  }
}
