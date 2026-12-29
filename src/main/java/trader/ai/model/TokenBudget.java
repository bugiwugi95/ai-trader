package trader.ai.model;

import java.util.*;
import trader.ai.repository.DecisionRepository.BudgetUsage;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

public enum TokenBudget {
  LITE("Наблюдатель · Lite", Model.LITE, Purpose.TRADING),
  ULTRA("Трейдер · Ultra", Model.ULTRA, Purpose.TRADING),
  MAX("Контролёр · Max", Model.MAX, Purpose.TRADING),
  PRO("Исследователь · Pro", Model.PRO, Purpose.RESEARCH);

  public final String title;
  public final Model model;
  public final Purpose purpose;

  TokenBudget(String title, Model model, Purpose purpose) {
    this.title = title;
    this.model = model;
    this.purpose = purpose;
  }

  public static Optional<TokenBudget> role(String id) {
    return Arrays.stream(values()).filter(b -> b.model.id.equals(id)).findFirst();
  }

  public long limit(TradingProperties config, Map<TokenBudget, Long> overrides) {
    return overrides.getOrDefault(this, config.tokenLimit(model));
  }

  public record Balance(long limit, long spent, long reserved) {
    public long left() {
      return Math.max(0, limit - spent - reserved);
    }
  }

  public Balance balance(TradingProperties config, Map<TokenBudget, Long> overrides,
                         List<BudgetUsage> usage) {
    long spent = 0, reserved = 0;
    for (var u : usage)
      if (model.id.equals(u.model())) {
        spent += u.confirmed();
        reserved += u.unknown();
      }
    return new Balance(limit(config, overrides), spent, reserved);
  }
}
