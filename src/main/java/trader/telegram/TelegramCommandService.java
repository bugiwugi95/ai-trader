package trader.telegram;

import org.springframework.stereotype.Service;
import trader.telegram.repository.TelegramUpdateRepository;
import trader.trading.TradingScheduler;

@Service
record TelegramCommandService(TelegramUpdateRepository updates, TradingScheduler scheduler) {
  long offset() {
    return updates.offset();
  }

  boolean accept(long next, boolean allowed, String command) {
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
