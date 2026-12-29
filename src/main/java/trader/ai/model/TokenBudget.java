package trader.ai.model;

import java.util.*;
import trader.ai.repository.DecisionRepository.BudgetUsage;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

public enum TokenBudget {
  TOTAL("Общий", null, null),
  TRADING("Торговля", null, Purpose.TRADING),
  RESEARCH("Исследования", null, Purpose.RESEARCH),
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

  public static TokenBudget group(Purpose purpose) {
    return purpose == Purpose.TRADING ? TRADING : RESEARCH;
  }

  public static Optional<TokenBudget> role(String id, Purpose purpose) {
    return Arrays.stream(values()).filter(b -> b.model != null && b.model.id.equals(id)
        && b.purpose == purpose).findFirst();
  }

  public long limit(TradingProperties config, Map<TokenBudget, Long> overrides) {
    if (overrides.containsKey(this)) return overrides.get(this);
    if (this == TOTAL) return config.dailyTokens() == null ? config.totalLimit() : config.dailyTokens();
    if (model != null) return config.tokenLimit(model, purpose);
    return Arrays.stream(Model.values()).mapToLong(m -> config.tokenLimit(m, purpose)).sum();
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
      if ((purpose == null || purpose == u.purpose()) && (model == null || model.id.equals(u.model()))) {
        spent += u.confirmed();
        reserved += u.unknown();
      }
    return new Balance(limit(config, overrides), spent, reserved);
  }
}
