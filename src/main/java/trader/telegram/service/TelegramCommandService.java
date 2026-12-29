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
    return dispatch(next, allowed, command, false) != null;
  }

  public String dispatch(long next, boolean allowed, String command, boolean button) {
    var screen = updates.accept(next, allowed, command, button);
    if (screen == null) return null;
    return switch (screen) {
      case "/run", "/algo_on" -> {
        scheduler.start();
        yield screen.equals("/run") ? screen : "/settings";
      }
      case "/stop", "/algo_off" -> {
        scheduler.stop();
        yield screen.equals("/stop") ? screen : "/settings";
      }
      case "/shadow_on", "/shadow_off" -> "/settings";
      default -> screen;
    };
  }
}
