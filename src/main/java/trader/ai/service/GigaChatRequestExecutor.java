package trader.ai.service;

import static trader.ai.service.AiDecisionService.RESERVE;

import java.time.*;
import java.util.concurrent.*;
import trader.ai.client.AiProvider;
import trader.ai.model.TokenBudget;
import trader.ai.exception.InvalidDecisionException;
import trader.ai.repository.DecisionRepository;
import trader.ai.service.GigaChatQueue.*;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;

record GigaChatRequestExecutor(
    AiProvider provider, TradingProperties properties, DecisionRepository decisions) {
  private static boolean expired(Job job) {
    return job.result().isDone() || !Instant.now().isBefore(job.expires());
  }

  Answer request(Job job) throws TimeoutException {
    Key k = job.key();
    var limits = decisions.limits();
    var usage = decisions.budgets();
    var total = TokenBudget.TOTAL.balance(properties, limits, usage);
    var group = TokenBudget.group(k.purpose()).balance(properties, limits, usage);
    long limit = TokenBudget.role(k.model().id, k.purpose())
        .map(b -> b.limit(properties, limits)).orElse(properties.tokenLimit(k.model(), k.purpose()));
    long charged = usage.stream()
        .filter(u -> u.model().equals(k.model().id) && u.purpose() == k.purpose())
        .mapToLong(DecisionRepository.BudgetUsage::charged).sum();
    if (total.limit() == 0 || group.limit() == 0 || limit == 0)
      throw new AiDecisionService.TokenLimitException("ZERO_BUDGET");
    long left = Math.min(total.left(), Math.min(group.left(), limit - charged));
    if (left <= 0) throw new AiDecisionService.TokenLimitException("EXHAUSTED");
    if (left < RESERVE) throw new AiDecisionService.TokenLimitException();
    if (k.mode() == Mode.MULTI_AGENT && k.portfolio() != null && decisions.shadowBlocked(k.snapshot()))
      throw new CancellationException();
    int reserve =
        k.mode() == Mode.MULTI_AGENT
            ? Math.max(RESERVE, Math.addExact(provider.promptTokens(k.model(), job.prompt()), 512))
            : RESERVE;
    if (reserve > left) throw new AiDecisionService.TokenLimitException();
    if (expired(job)) throw new TimeoutException();
    long id =
        decisions
            .reserve(
                k.portfolio(),
                k.model().id,
                k.mode(),
                k.purpose(),
                total.limit(),
                limit,
                group.limit(),
                reserve,
                k.snapshot())
            .orElseThrow(AiDecisionService.TokenLimitException::new);
    if (expired(job)) {
      decisions.tokens(id, 0);
      throw new TimeoutException();
    }
    try {
      var reply = provider.ask(k.model(), job.prompt());
      if (reply.tokens() < 1) throw new InvalidDecisionException("Неизвестен расход токенов");
      decisions.tokens(id, reply.tokens());
      if (reply.tokens() > reserve)
        throw new InvalidDecisionException("Ответ превысил резерв токенов");
      if (!reply.complete()) throw new InvalidDecisionException("Генерация не завершена");
      if (expired(job)) {
        decisions.reject(id, "Ответ устарел");
        throw new TimeoutException();
      }
      if (k.mode() != Mode.MULTI_AGENT && k.purpose() == Purpose.RESEARCH)
        decisions.complete(id, "Исследование", "{}");
      return new Answer(id, reply);
    } catch (InvalidDecisionException e) {
      decisions.reject(id, e.getMessage());
      throw e;
    }
  }
}
