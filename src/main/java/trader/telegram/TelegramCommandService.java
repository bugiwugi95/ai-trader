package trader.telegram;

import org.springframework.stereotype.Service;
import trader.telegram.repository.TelegramUpdateRepository;

@Service
record TelegramCommandService(TelegramUpdateRepository updates) {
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
    return updates.accept(next, running) && allowed;
  }
}
