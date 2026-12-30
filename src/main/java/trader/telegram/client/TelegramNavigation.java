package trader.telegram.client;

import java.util.*;
import trader.ai.model.TokenBudget;
import org.springframework.stereotype.Component;

@Component
public class TelegramNavigation {
  private static final Map<String, String> LABELS =
      Map.ofEntries(
          Map.entry("/start", "🏠 Главное меню"),
          Map.entry("/status", "📊 Статус"),
          Map.entry("/portfolio", "💼 Портфели"),
          Map.entry("/trades", "📈 Сделки"),
          Map.entry("/models", "🤖 Решения ИИ"),
          Map.entry("/analysis", "🔍 Рынок"),
          Map.entry("/report", "💰 Доходность"),
          Map.entry("/tokens", "🧮 Токены"),
          Map.entry("/agents", "🧠 Мультиагентная система"),
          Map.entry("/check_models", "Проверить модели GigaChat"),
          Map.entry("/budgets", "🧮 Бюджеты ИИ"),
          Map.entry("/cancel", "Отмена"),
          Map.entry("/algo_on", "Алгоритм ▶"),
          Map.entry("/algo_off", "Алгоритм ⏹"),
          Map.entry("/shadow_on", "MULTI_AGENT ▶"),
          Map.entry("/shadow_off", "MULTI_AGENT ⏹"),
          Map.entry("/settings", "⚙️ Настройки"),
          Map.entry("/run", "▶️ Запустить"),
          Map.entry("/stop", "⏹ STOP · остановить всё"),
          Map.entry("/summaries_on", "Включить сводки"),
          Map.entry("/summaries_off", "Отключить сводки"));
  public static final List<String> MENU =
      List.of("/status", "/analysis", "/trades", "/settings");

  private static List<Map<String, String>> row(String... keys) {
    return Arrays.stream(keys)
        .map(key -> Map.of("text", LABELS.get(key), "callback_data", key))
        .toList();
  }

  public Map<String, List<List<Map<String, String>>>> keyboard(String screen) {
    var rows = new ArrayList<List<Map<String, String>>>();
    switch (screen) {
      case "/start" -> {
        for (int i = 0; i < MENU.size(); i += 2) rows.add(row(MENU.get(i), MENU.get(i + 1)));
      }
      case "/settings", "/summaries_on", "/summaries_off" -> {
        rows.add(row("/budgets"));
        rows.add(row("/algo_on", "/algo_off"));
        rows.add(row("/shadow_on", "/shadow_off"));
        rows.add(row("/stop"));
      }
      case "/budgets", "/saved", "/expired" -> {
        for (var b : TokenBudget.values())
          rows.add(List.of(Map.of("text", "✏️ " + b.title, "callback_data", "/edit_" + b.name())));
        rows.add(List.of(Map.of("text", "Назад", "callback_data", "/settings")));
      }
      default -> {}
    }
    if (screen.startsWith("/confirm_"))
      rows.add(List.of(Map.of("text", "Подтвердить", "callback_data",
          screen.replace("/confirm_", "/save_"))));
    if (screen.startsWith("/confirm_") || screen.equals("/input") || screen.equals("/invalid"))
      rows.add(List.of(Map.of("text", "Назад", "callback_data", "/budgets"),
          Map.of("text", "Отмена", "callback_data", "/cancel")));
    if (!screen.equals("/start")) rows.add(row("/start"));
    return Map.of("inline_keyboard", rows);
  }
}
