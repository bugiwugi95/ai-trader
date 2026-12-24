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
import trader.trading.CycleReport;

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
    return db
        .query(
            """
            select c.started_at, c.next_at, filtered.results, filtered.has_errors
            from trading_cycles c
            cross join lateral (
              select jsonb_agg(entry order by position) as results,
                     bool_or((entry->>'error')::boolean) as has_errors
              from jsonb_array_elements(c.results) with ordinality as items(entry, position)
              where split_part(entry->>'portfolio', ' ', 1) = any(?)
            ) filtered
            where filtered.results is not null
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
            new SqlArrayValue("text", properties.experiments().toArray()))
        .stream()
        .findFirst();
  }

  public boolean notificationsEnabled() {
    return Boolean.TRUE.equals(
        db.queryForObject("select cycle_notifications from settings", Boolean.class));
  }
}
