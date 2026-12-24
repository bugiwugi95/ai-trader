package trader.ai;

import trader.config.TradingProperties.Model;

public interface AiProvider {
  record Reply(int tokens, boolean complete, String text) {}

  Reply ask(Model model, String prompt);
}
