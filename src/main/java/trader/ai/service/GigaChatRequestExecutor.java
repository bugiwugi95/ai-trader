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
    var balance = TokenBudget.valueOf(k.model().name()).balance(properties, limits, usage);
    if (balance.limit() == 0) throw new AiDecisionService.TokenLimitException("ZERO_BUDGET");
    long left = balance.left();
    if (left <= 0) throw new AiDecisionService.TokenLimitException("EXHAUSTED");
    if (left < RESERVE) throw new AiDecisionService.TokenLimitException();
    if (k.mode() == Mode.MULTI_AGENT && k.portfolio() != null && decisions.shadowBlocked(k.snapshot()))
      throw new CancellationException();
    if (expired(job)) throw new TimeoutException();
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
                balance.limit(),
                reserve,
                k.snapshot())
            .orElseThrow(AiDecisionService.TokenLimitException::new);
    if (expired(job)) {
      decisions.tokens(id, 0);
      throw new TimeoutException();
    }
    AiProvider.Reply reply;
    try {
      reply = provider.ask(k.model(), job.prompt());
    } catch (RuntimeException e) {
      String code = e instanceof InvalidDecisionException ? "INVALID_USAGE" : "PROVIDER";
      decisions.reject(id, code);
      decisions.recordFailure(id, code, null);
      throw e;
    }
    try {
      if (reply.tokens() < 1) throw new InvalidDecisionException("Неизвестен расход токенов");
      decisions.tokens(id, reply.tokens());
      if (reply.tokens() > reserve)
        throw new InvalidDecisionException("Ответ превысил резерв токенов");
      if (expired(job)) {
        decisions.reject(id, "Ответ устарел");
        decisions.recordFailure(id, "STALE_REPLY", reply.text());
        throw new TimeoutException();
      }
      var answer = new Answer(id, reply);
      if (k.mode() != Mode.MULTI_AGENT && k.purpose() == Purpose.RESEARCH) {
        answer.content();
        decisions.complete(id, "Исследование", "{}");
      }
      return answer;
    } catch (InvalidDecisionException e) {
      decisions.reject(id, e.getMessage());
      decisions.recordFailure(id, reply.complete() ? "INVALID_USAGE" : "INCOMPLETE", reply.text());
      throw e;
    }
  }
}
