package trader.ai.service;

import static trader.ai.service.AiDecisionService.RESERVE;

import java.time.*;
import java.util.concurrent.*;
import trader.ai.client.AiProvider;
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
    if (properties.tokenLimit(k.model(), k.purpose()) < RESERVE
        || properties.totalLimit() < RESERVE) throw new AiDecisionService.TokenLimitException();
    if (k.mode() == Mode.MULTI_AGENT
        && (decisions.used() > properties.totalLimit() - RESERVE
            || decisions.used(k.model().id, k.purpose())
                > properties.tokenLimit(k.model(), k.purpose()) - RESERVE))
      throw new AiDecisionService.TokenLimitException();
    int reserve =
        k.mode() == Mode.MULTI_AGENT
            ? Math.max(RESERVE, Math.addExact(provider.promptTokens(k.model(), job.prompt()), 512))
            : RESERVE;
    if (expired(job)) throw new TimeoutException();
    long id =
        decisions
            .reserve(
                k.portfolio(),
                k.model().id,
                k.mode(),
                k.purpose(),
                properties.totalLimit(),
                properties.tokenLimit(k.model(), k.purpose()),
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
