package trader.telegram.service;

import org.springframework.stereotype.Service;
import trader.telegram.repository.TelegramUpdateRepository;
import trader.trading.scheduler.TradingScheduler;

@Service
public record TelegramCommandService(TelegramUpdateRepository updates, TradingScheduler scheduler) {
  public long offset() {
    return updates.offset();
  }

  public boolean accept(long next, boolean allowed, String command) {
    Boolean running =
        allowed
            ? switch (command) {
              case "/run" -> true;
              case "/stop" -> false;
              default -> null;
            }
            : null;
    Boolean notifications =
        allowed
            ? switch (command) {
              case "/summaries_on" -> true;
              case "/summaries_off" -> false;
              default -> null;
            }
            : null;
    if (!updates.accept(next, running, notifications) || !allowed) return false;
    if (Boolean.TRUE.equals(running)) scheduler.start();
    if (Boolean.FALSE.equals(running)) scheduler.stop();
    return true;
  }
}
