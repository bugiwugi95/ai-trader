package trader.telegram;

import java.util.*;
import org.springframework.stereotype.Component;
import trader.config.Options;
import trader.portfolio.*;
import trader.portfolio.repository.ReportRepository;

@Component
record Reports(Options c, Ledger ledger, ReportRepository queries) {
  private String rows(List<String> list) {
    return list.isEmpty() ? "Пока нет данных" : String.join("\n", list);
  }

  String answer(String command) {
    String prefix =
        c.demo() ? "ДЕМО · синтетические данные\n" : "Эксперимент · без реальных заявок\n";
    return prefix
        + switch (command) {
          case "/stop", "/run", "/status" ->
              (ledger.running()
                      ? "Запущен, анализ по расписанию"
                      : "Остановлен, позиции не закрываются")
                  + "\nЗаявок на сверке: "
                  + queries.pending();
          case "/portfolio", "/report" -> summary(command.equals("/report"));
          case "/trades" -> rows(queries.trades());
          case "/analysis" -> rows(queries.analysis());
          case "/models" -> rows(queries.models());
          case "/tokens" ->
              rows(queries.tokens())
                  + "\nЛимит в день "
                  + c.dailyTokens()
                  + ". Резерв без данных — 1536 за вызов.";
          case "/settings" ->
              ("Интервал %d мин, RSI %d, EMA %d/%d, MACD %d\n"
                      + "Позиция %.1f%%, дневной убыток %.1f%%, просадка %.1f%%, стоп %.1f%%, цель"
                      + " %.1f%%\n"
                      + "Модель %s, каскад до %d вызовов. Изменения через конфигурацию.")
                  .formatted(
                      c.minutes(),
                      c.rsi(),
                      c.fast(),
                      c.slow(),
                      c.signal(),
                      100 * c.position(),
                      100 * c.dailyLoss(),
                      100 * c.drawdown(),
                      100 * c.stopLoss(),
                      100 * c.takeProfit(),
                      c.single().id,
                      c.calls());
          default -> "AI Trader · главное меню\nВыберите действие";
        };
  }

  String summary(boolean report) {
    var out = new StringBuilder();
    for (var m : c.markets())
      for (var mode : c.modes()) {
        String id = c.id(m, mode);
        Book b = ledger.load(id);
        out.append(id).append(" · %.2f %s".formatted(b.equity(), m.currency()));
        out.append(
                report
                    ? " · с начала %+.2f%%, за день %+.2f%%, от пика %+.2f%%"
                        .formatted(b.change(b.initial()), b.change(b.opening()), b.change(b.peak()))
                    : " · доступно %.2f, позиция %.8f, вход %.2f, цена %.2f"
                        .formatted(b.cash(), b.qty(), b.entry(), b.mark()))
            .append("\n");
      }
    return out.toString();
  }
}
