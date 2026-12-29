package trader.market.repository;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import trader.client.JsonWriter;
import trader.market.client.SberMarket.Frame;
import trader.research.service.Backtester.*;

@Component
public record HistoryRepository(JdbcTemplate db, ObjectMapper mapper) {
  public TreeMap<Instant, Candle> cached(Frame frame, Instant left, Instant right) {
    var bars = new TreeMap<Instant, Candle>();
    if (db != null)
      db.query(
          """
        select candle from sber_history where frame=? and start_at>=? and start_at<? order by start_at desc limit 5000
        """,
          rs -> {
            try {
              var bar = mapper.readValue(rs.getString(1), Candle.class);
              bars.put(bar.start(), bar);
            } catch (IOException e) {
              throw new IllegalStateException(e);
            }
          },
          frame.name(),
          Timestamp.from(left),
          Timestamp.from(right));
    return bars;
  }

  public void save(Frame frame, List<Candle> fresh) {
    if (db == null || fresh.isEmpty()) return;
    db.batchUpdate(
        "insert into sber_history values(?,?,?::jsonb) on conflict do nothing",
        fresh,
        250,
        (ps, c) -> {
          ps.setString(1, frame.name());
          ps.setTimestamp(2, Timestamp.from(c.start()));
          ps.setString(3, JsonWriter.write(mapper, c));
        });
    db.update(
        """
        delete from sber_history where frame=? and start_at in
          (select start_at from sber_history where frame=? order by start_at desc offset 5000)
        """,
        frame.name(),
        frame.name());
  }
}
