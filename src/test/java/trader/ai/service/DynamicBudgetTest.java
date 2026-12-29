package trader.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import trader.ai.client.AiProvider;
import trader.ai.model.TokenBudget;
import trader.ai.repository.DecisionRepository;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.telegram.service.TelegramCommandService;
import trader.trading.scheduler.TradingScheduler;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Transactional
class DynamicBudgetTest {
  @MockitoBean TradingScheduler backgroundScheduler;
  @Autowired JdbcTemplate db;
  @Autowired TelegramCommandService commands;
  @Autowired TradingProperties config;
  @Autowired DecisionRepository decisions;

  private void set(TokenBudget b, long value) {
    long n = commands.offset();
    commands.dispatch(++n, true, "/edit_" + b.name(), true);
    commands.dispatch(++n, true, Long.toString(value), false);
    assertEquals("/saved", commands.dispatch(n + 1, true, "/save_" + n, true));
  }

  @Test
  void sameExecutorResumesOnlyAfterAllLimitsAllowItsReservation() throws Exception {
    var provider = mock(AiProvider.class);
    var executor = new GigaChatRequestExecutor(provider, config, decisions);
    commands.dispatch(commands.offset() + 1, true, "/run", true);
    var id = config.id(Market.STOCK, Mode.MULTI_AGENT);
    var snapshot = UUID.randomUUID();
    db.update("""
        insert into agent_memory(snapshot,role,model,prompt_version,skills,facts,generation,expires)
        select ?,'OBSERVER',?,3,'{}','{}',generation,now()+interval '1 minute' from settings
        """, snapshot, Model.LITE.id);
    var key = new GigaChatQueue.Key(id, Mode.MULTI_AGENT, Model.LITE, Purpose.TRADING, snapshot);
    var job = new GigaChatQueue.Job(key, "fixture", Instant.now().plusSeconds(60), new CompletableFuture<>());
    for (var b : new TokenBudget[]{TokenBudget.TOTAL, TokenBudget.LITE, TokenBudget.TRADING}) {
      assertThrows(AiDecisionService.TokenLimitException.class, () -> executor.request(job));
      set(b, 3000);
    }
    verifyNoInteractions(provider);
    when(provider.promptTokens(Model.LITE, "fixture")).thenReturn(1100);
    when(provider.ask(Model.LITE, "fixture")).thenReturn(new AiProvider.Reply(200, true, "{}"));
    executor.request(job);
    assertEquals(200, decisions.used(Model.LITE.id, Purpose.TRADING));
    set(TokenBudget.TRADING, 150);
    assertThrows(AiDecisionService.TokenLimitException.class, () -> executor.request(job));
    verify(provider, times(1)).ask(any(), anyString());
    assertEquals(200, decisions.used(Model.LITE.id, Purpose.TRADING));
  }
}
