package trader.market.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import trader.client.TInvestClient;
import trader.market.client.SberMarket;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class HistoryDatabaseTest {
  @Autowired JdbcTemplate db;
  @Autowired ObjectMapper mapper;
  @MockitoBean TradingScheduler background;

  @Test
  void pagesSessionsRepairsOneHoleAndReusesLocalCache() throws Exception {
    var api = mock(TInvestClient.class);
    var history = new SberHistory(api, "", db, mapper);
    var first = Instant.parse("2025-05-01T00:00:00Z");
    var end = first.plus(Duration.ofDays(5));
    var schedule = mapper.createObjectNode();
    var days = schedule.putArray("exchanges").addObject().put("exchange", "MOEX").putArray("days");
    for (int i = 0; i < 5; i++) {
      var start = first.plus(Duration.ofDays(i));
      days.addObject()
          .put("isTradingDay", true)
          .put("startTime", start.toString())
          .put("endTime", start.plusSeconds(3600).toString());
    }
    when(api.stock(eq("InstrumentsService/TradingSchedules"), any())).thenReturn(schedule);
    var calls = new AtomicInteger();
    when(api.stock(eq("MarketDataService/GetCandles"), any()))
        .thenAnswer(
            invocation -> {
              Map<String, String> params = invocation.getArgument(1);
              var from = Instant.parse(params.get("from"));
              var to = Instant.parse(params.get("to"));
              int page = calls.incrementAndGet();
              var response = mapper.createObjectNode();
              var batch = response.putArray("candles");
              for (int i = 0; i < 60 && from.plusSeconds(i * 60L).isBefore(to); i++) {
                if (page == 1 && i == 12) continue;
                var bar =
                    batch
                        .addObject()
                        .put("isComplete", true)
                        .put("time", from.plusSeconds(i * 60L).toString())
                        .put("volume", "10");
                for (String column : List.of("open", "high", "low", "close"))
                  bar.putObject(column).put("units", "300");
                if (i == 10) batch.add(bar.deepCopy());
              }
              return response;
            });
    var data = history.load(end, SberMarket.Frame.M1);
    assertEquals(300, data.bars().size());
    assertEquals(6, calls.get());
    assertEquals(data, history.load(end, SberMarket.Frame.M1));
    assertEquals(6, calls.get());
  }
}
