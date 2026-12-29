package trader.ai;

import static org.junit.jupiter.api.Assertions.*;
import static trader.config.TradingProperties.AgentRole.*;

import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

class TradingSkillCatalogTest {
  @Test
  void selectiveLoadingChecksAllDeclaredVersionsRolesAndHashes() throws IOException {
    var catalog = new TradingSkillCatalog();
    var roles = Map.of("market-analysis", OBSERVER, "market-regime", OBSERVER,
        "strategy-selection", TRADER, "strategy-research", RESEARCHER, "backtesting", RESEARCHER,
        "risk-management", REVIEWER, "trade-execution", TRADER, "decision-review", REVIEWER,
        "performance-analysis", RESEARCHER, "session-planning", TRADER);
    var hashes = new HashSet<String>();
    for (var entry : roles.entrySet()) {
      var s = catalog.load(entry.getKey(), 1, entry.getValue());
      assertTrue(hashes.add(s.sha256()));
      for (String section : List.of("Назначение", "Входные данные", "Порядок анализа",
          "Допустимый результат", "Ограничения", "Источники знаний"))
        assertTrue(s.markdown().contains("## " + section));
      assertThrows(IOException.class, () -> TradingSkillCatalog.verify(s.id(), 1, s.sha256(), new byte[1]));
    }
    assertThrows(IllegalArgumentException.class, () -> catalog.load("../application", 1, TRADER));
    assertThrows(IllegalArgumentException.class, () -> catalog.load("trade-execution", 2, TRADER));
    assertThrows(IllegalArgumentException.class, () -> catalog.load("decision-review", 1, TRADER));
  }
}
