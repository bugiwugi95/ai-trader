package trader.trading;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import trader.ai.*;
import trader.config.*;
import trader.config.Options.*;
import trader.market.Indicators;
import trader.portfolio.Book;
import trader.risk.Risk;

class CoreTest {
  final Options c =
      new Options(
          false,
          15,
          Set.of(Market.STOCK),
          Set.of(Mode.ALGO),
          false,
          false,
          Mode.ALGO,
          1000,
          Model.PRO,
          2,
          10000,
          .75,
          14,
          12,
          26,
          9,
          30,
          70,
          .15,
          .03,
          .1,
          .03,
          .06,
          .001,
          .001);
  final Risk risk = new Risk(c);
  final Book b = new Book(100000);
  final ObjectMapper mapper = new ObjectMapper();
  final Giga giga = mock(Giga.class);
  final JdbcTemplate db = mock(JdbcTemplate.class);
  final Advisor advisor =
      new Advisor(
          giga, c, new trader.ai.repository.DecisionRepository(db), new Web(mapper), mapper);
  final Indicators signal = new Indicators(300, 55, 301, 299, 2, 1, Side.BUY);

  @Test
  void legacyBalance() throws Exception {
    var legacy =
        mapper.readValue(
            "{\"cash\":0.3,\"initial\":0.3,\"qty\":0,\"entry\":0,\"mark\":0.1,\"opening\":0.3,\"peak\":0.3,\"candle\":7}",
            Book.class);
    legacy.apply(Side.BUY, new Book.Fill(3, 0.1, 0));
    var restored = mapper.readValue(mapper.writeValueAsString(legacy), Book.class);
    assertEquals(7, restored.candle());
    assertEquals(0, restored.cash().signum());
    assertEquals(0, restored.equity().compareTo(new java.math.BigDecimal("0.3")));
  }

  @BeforeEach
  void start() {
    when(db.queryForObject(anyString(), eq(Integer.class), eq(1536))).thenReturn(0);
    when(db.queryForObject(anyString(), eq(Long.class), anyString(), anyString())).thenReturn(0L);
    b.update(300, LocalDate.now());
  }

  @Test
  void flat() {
    var d = Indicators.of(Collections.nCopies(90, 250d), c);
    assertEquals(50, d.rsi());
    assertEquals(250, d.fast());
    assertEquals(0, d.macd());
    assertEquals(Side.HOLD, d.side());
  }

  @Test
  void momentum() {
    var p = new ArrayList<>(Collections.nCopies(60, 100d));
    for (int i = 0; i < 14; i++) p.add(100 + i * .1 + (i % 2));
    assertEquals(Side.BUY, Indicators.of(p, c).side());
    assertEquals(Side.SELL, Indicators.of(p.stream().map(x -> 200 - x).toList(), c).side());
    p.add(Double.NaN);
    assertThrows(IllegalArgumentException.class, () -> Indicators.of(p, c));
  }

  @Test
  void lotAndCosts() {
    var broker = new trader.broker.PaperBroker(c);
    double q = risk.size(b, Market.STOCK, Side.BUY);
    assertEquals(40, q);
    b.apply(Side.BUY, broker.paper(Side.BUY, q, java.math.BigDecimal.valueOf(300)));
    assertEquals(100000 - 12000 * 1.001 * 1.001, b.cash().doubleValue(), 1e-6);
    assertEquals(0, risk.size(b, Market.STOCK, Side.BUY));
    b.apply(Side.SELL, broker.paper(Side.SELL, q, java.math.BigDecimal.valueOf(310)));
    assertEquals(
        100000 - 12000 * 1.001 * 1.001 + 12400 * .999 * .999, b.equity().doubleValue(), 1e-6);
    assertEquals(0, b.qty().doubleValue());
  }

  @Test
  void noShortOrCredit() {
    assertThrows(IllegalStateException.class, () -> b.apply(Side.SELL, new Book.Fill(1, 10, 0)));
    assertThrows(IllegalStateException.class, () -> b.apply(Side.BUY, new Book.Fill(1000, 100, 1)));
    assertEquals(100000, b.cash().doubleValue());
  }

  @Test
  void stops() throws Exception {
    b.apply(Side.BUY, new Book.Fill(10, 300, 0));
    mapper.updateValue(b, Map.of("mark", 290));
    assertEquals("Стоп-лосс", risk.limit(b));
    mapper.updateValue(b, Map.of("mark", 320));
    assertEquals("Фиксация прибыли", risk.limit(b));
    mapper.updateValue(b, Map.of("opening", 106000));
    assertEquals("Дневной убыток", risk.limit(b));
    mapper.updateValue(b, Map.of("peak", 120000));
    assertEquals("Максимальная просадка", risk.limit(b));
    assertEquals(10, risk.size(b, Market.STOCK, Side.SELL));
  }

  @Test
  void freezeNewEntries() throws Exception {
    mapper.updateValue(b, Map.of("cash", 96000));
    assertEquals(0, risk.size(b, Market.STOCK, Side.BUY));
    b.update(300, LocalDate.now().plusDays(1));
    assertTrue(risk.size(b, Market.STOCK, Side.BUY) > 0);
    mapper.updateValue(b, Map.of("peak", 110000));
    assertEquals(0, risk.size(b, Market.STOCK, Side.BUY));
  }

  String answer(boolean review) {
    return """
    {"action":"BUY","instrument":"SBER","reason":"Рост","confidence":0.9,"review":%s}
    """
        .formatted(review);
  }

  AiProvider.Reply response(String text) {
    return new AiProvider.Reply(145, true, text);
  }

  @Test
  void strictJson() {
    for (String bad :
        List.of(
            "{}",
            answer(false) + "{}",
            answer(false).replace("0.9", "1.2"),
            answer(false).replace("SBER", "BTC"),
            answer(false).replace("false", "0"),
            answer(false).replace("BUY", "SHORT")))
      assertThrows(IllegalArgumentException.class, () -> advisor.parse(bad, "SBER"));
  }

  @Test
  void escalation() {
    when(giga.ask(eq(Model.LITE), anyString())).thenReturn(response(answer(true)));
    when(giga.ask(eq(Model.PRO), anyString())).thenReturn(response(answer(false)));
    assertEquals(Side.BUY, advisor.confirm("x", Mode.CASCADE, "SBER", signal));
    verify(db, times(2)).update("update decisions set tokens=? where id=?", 145, 0L);
    verify(giga, times(2)).ask(any(), anyString());
  }

  @Test
  void ambiguous() {
    when(giga.ask(any(), anyString())).thenReturn(response(answer(true)));
    assertEquals(Side.HOLD, advisor.confirm("x", Mode.CASCADE, "SBER", signal));
    verify(giga, times(2)).ask(any(), anyString());
  }

  @Test
  void failedApi() {
    when(giga.ask(any(), anyString())).thenThrow(new IllegalStateException());
    assertThrows(
        IllegalStateException.class, () -> advisor.confirm("x", Mode.CASCADE, "SBER", signal));
    verify(giga).ask(eq(Model.LITE), anyString());
  }

  @Test
  void invalidStillCounted() {
    when(giga.ask(any(), anyString())).thenReturn(response("error"));
    assertThrows(
        IllegalArgumentException.class, () -> advisor.confirm("x", Mode.SINGLE, "SBER", signal));
    verify(db).update("update decisions set tokens=? where id=?", 145, 0L);
  }

  @Test
  void exhausted() {
    when(db.queryForObject(anyString(), eq(Integer.class), eq(1536))).thenReturn(9000);
    assertThrows(
        IllegalStateException.class, () -> advisor.confirm("x", Mode.CASCADE, "SBER", signal));
    verifyNoInteractions(giga);
  }
}
