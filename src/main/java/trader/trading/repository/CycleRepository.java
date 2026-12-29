package trader.trading.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import trader.client.JsonWriter;
import trader.config.TradingProperties;
import trader.trading.dto.CycleReport;

@Repository
public class CycleRepository {
  private final JdbcTemplate db;
  private final ObjectMapper mapper;

  private final TradingProperties properties;

  public CycleRepository(JdbcTemplate db, ObjectMapper mapper, TradingProperties properties) {
    this.properties = properties;
    this.db = db;
    this.mapper = mapper;
  }

  public void save(CycleReport report) {
    db.update(
        "insert into trading_cycles(started_at,next_at,results,has_errors) values(?,?,?::jsonb,?)",
        Timestamp.from(report.startedAt()),
        report.nextAt() == null ? null : Timestamp.from(report.nextAt()),
        JsonWriter.write(mapper, report.results()),
        report.hasErrors());
  }

  public Optional<CycleReport> latest() {
    return find(false, false);
  }

  public Optional<CycleReport> successful() {
    return find(true, false);
  }

  public Optional<CycleReport> lastWithModels() {
    return find(false, true);
  }

  private Optional<CycleReport> find(boolean successfulOnly, boolean withCalls) {
    return db
        .query(
            """
            select c.started_at, c.next_at, filtered.results, filtered.has_errors
            from trading_cycles c
            cross join lateral (
              select jsonb_agg(entry order by position) as results,
                     bool_or((entry->>'error')::boolean) as has_errors
              from jsonb_array_elements(c.results) with ordinality as items(entry, position)
              where entry->>'symbol'='SBER' and split_part(entry->>'portfolio', ' ', 1) = any(?)
            ) filtered
            where filtered.results is not null
            and (not ? or (not filtered.has_errors and exists(
              select 1 from jsonb_array_elements(filtered.results) row_data
              where row_data->>'decision' is not null and row_data->>'outcome'<>'Свеча уже обработана')))
            and (not ? or exists(
              select 1 from decisions d where d.at_time>=c.started_at
              and d.at_time<coalesce(c.finished_at,(select min(started_at) from trading_cycles where started_at>c.started_at),c.next_at,now())
              and exists(select 1 from jsonb_array_elements(filtered.results) item where item->>'portfolio'=d.portfolio)))
            order by c.id desc limit 1
            """,
            (rs, i) -> {
              var next = rs.getTimestamp(2);
              try {
                return new CycleReport(
                    rs.getTimestamp(1).toInstant(),
                    next == null ? null : next.toInstant(),
                    mapper.readValue(
                        rs.getString(3), new TypeReference<List<CycleReport.Result>>() {}),
                    rs.getBoolean(4));
              } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new SQLException("Ошибка чтения анализа", e);
              }
            },
            new SqlArrayValue("text", properties.experiments().toArray()),
            successfulOnly,
            withCalls)
        .stream()
        .findFirst();
  }

  public boolean notificationsEnabled() {
    return Boolean.TRUE.equals(
        db.queryForObject("select cycle_notifications from settings", Boolean.class));
  }
}
