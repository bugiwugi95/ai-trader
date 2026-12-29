package trader.ai.client;

import trader.config.TradingProperties.Model;

public interface AiProvider {
  record Reply(int tokens, boolean complete, String text) {}

  // Offline fixtures have no tokenizer and no network cost.
  default int promptTokens(Model model, String prompt) {
    return 0;
  }

  Reply ask(Model model, String prompt);
}
