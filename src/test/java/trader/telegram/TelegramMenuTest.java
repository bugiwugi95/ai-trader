package trader.telegram;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "spring.datasource.url=${TEST_DB_URL}")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql:.*")
class TelegramMenuTest {
  @Autowired ReportService reports;

  @Test
  void allCommands() {
    for (String cmd : TelegramBot.commands)
      assertTrue(reports.answer("/" + cmd).startsWith("ДЕМО"));
  }
}
