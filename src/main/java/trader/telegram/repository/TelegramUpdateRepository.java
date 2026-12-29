package trader.telegram.repository;

import java.util.Arrays;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import trader.AiTraderApplication;
import trader.ai.model.TokenBudget;

@Repository
public class TelegramUpdateRepository {
  private final JdbcTemplate db;

  public TelegramUpdateRepository(JdbcTemplate db) {
    this.db = db;
  }

  public long offset() {
    return db.queryForObject("select next_update from settings", Long.class);
  }

  public record Edit(TokenBudget budget, Long value, Long confirmation) {}

  public Edit edit() {
    return db.queryForObject(
        "select case when editing_budget in ('LITE','MAX','ULTRA','PRO') then editing_budget end,proposed_tokens,confirmation from settings where id=1",
        (rs, i) -> rs.getString(1) == null ? null : new Edit(TokenBudget.valueOf(rs.getString(1)),
            rs.getObject(2, Long.class), rs.getObject(3, Long.class)));
  }

  private void clear() {
    db.update("update settings set editing_budget=null,proposed_tokens=null,confirmation=null where id=1");
  }

  // Consume the update and mutate its state under one lock, including the confirmation nonce.
  @Transactional
  public String accept(long next, boolean allowed, String input, boolean button) {
    if (db.update("update settings set next_update=? where id=1 and next_update<? and owner_id=?",
            next, next, AiTraderApplication.INSTANCE) == 0 || !allowed) return null;
    if (button && input.startsWith("/edit_")) {
      var key = Arrays.stream(TokenBudget.values())
          .filter(b -> input.equals("/edit_" + b.name())).findFirst();
      if (key.isEmpty()) return "/budgets";
      db.update("update settings set editing_budget=?,proposed_tokens=null,confirmation=null where id=1",
          key.get().name());
      return "/input";
    }
    if (button && input.startsWith("/save_")) {
      var edit = edit();
      if (edit == null || edit.value() == null || !input.equals("/save_" + edit.confirmation()))
        return "/expired";
      db.update("""
          insert into ai_limits(budget,tokens) values(?,?)
          on conflict (budget) do update set tokens=excluded.tokens
          """, edit.budget().name(), edit.value());
      clear();
      return "/saved";
    }
    if (!button && !input.startsWith("/")) {
      var edit = edit();
      if (edit == null) return "/start";
      if (edit.confirmation() != null)
        db.update("update settings set proposed_tokens=null,confirmation=null where id=1");
      if (!input.matches("[0-9]{1,19}")) return "/invalid";
      long value;
      try {
        value = Long.parseLong(input);
      } catch (NumberFormatException overflow) {
        return "/invalid";
      }
      db.update("update settings set proposed_tokens=?,confirmation=? where id=1", value, next);
      return "/confirm_" + next;
    }
    clear();
    switch (input) {
      case "/run", "/stop" -> {
        boolean run = input.equals("/run");
        db.update("""
            update settings set running=?,algo_enabled=?,shadow_enabled=?,halted=?,
              generation=generation+? where id=1
            """, run, run, run, !run, run ? 0 : 1);
      }
      case "/algo_on", "/algo_off" -> {
        boolean on = input.endsWith("_on");
        db.update("""
            update settings set algo_enabled=?,running=? or (running and shadow_enabled),
              shadow_enabled=running and shadow_enabled,halted=halted and not ? where id=1
            """, on, on, on);
      }
      case "/shadow_on", "/shadow_off" -> {
        boolean on = input.endsWith("_on");
        db.update("""
            update settings set shadow_enabled=?,running=? or (running and algo_enabled),
              algo_enabled=running and algo_enabled,halted=halted and not ?,
              generation=generation+case when shadow_enabled and not ? then 1 else 0 end where id=1
            """, on, on, on, on);
      }
      case "/summaries_on", "/summaries_off" ->
          db.update("update settings set cycle_notifications=? where id=1", input.endsWith("_on"));
      case "/cancel" -> { return "/budgets"; }
      default -> {
        if (input.startsWith("/confirm_") || input.startsWith("/save_")
            || input.equals("/saved") || input.equals("/input") || input.equals("/invalid"))
          return "/budgets";
      }
    }
    return input;
  }
}
