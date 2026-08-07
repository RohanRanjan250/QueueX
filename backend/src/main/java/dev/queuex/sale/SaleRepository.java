package dev.queuex.sale;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class SaleRepository {
    private static final String COLS = "id, name, price_paise, initial_stock, per_user_limit, hold_seconds, "
            + "starts_at, ends_at, status, bench_strategy";
    private static final RowMapper<Sale> MAPPER = (rs, i) -> new Sale(
            rs.getLong("id"), rs.getString("name"), rs.getLong("price_paise"), rs.getInt("initial_stock"),
            rs.getInt("per_user_limit"), rs.getInt("hold_seconds"),
            rs.getTimestamp("starts_at").toInstant(),
            rs.getTimestamp("ends_at") == null ? null : rs.getTimestamp("ends_at").toInstant(),
            rs.getString("status"), rs.getString("bench_strategy"));

    private final JdbcTemplate jdbc;

    public SaleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(String name, long pricePaise, int stock, int holdSeconds, Instant startsAt, Instant endsAt) {
        return jdbc.queryForObject("""
                INSERT INTO sales (name, price_paise, initial_stock, hold_seconds, starts_at, ends_at)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                name, pricePaise, stock, holdSeconds, Timestamp.from(startsAt),
                endsAt == null ? null : Timestamp.from(endsAt));
    }

    public Optional<Sale> find(long id) {
        return jdbc.query("SELECT " + COLS + " FROM sales WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    public List<Sale> all() {
        return jdbc.query("SELECT " + COLS + " FROM sales ORDER BY id DESC LIMIT 200", MAPPER);
    }

    /** Sales the background workers care about: not ended, or ended within the last hour. */
    public List<Sale> active() {
        return jdbc.query("SELECT " + COLS + " FROM sales WHERE status <> 'ENDED' "
                + "OR ends_at > now() - interval '1 hour' ORDER BY id", MAPPER);
    }

    public void updateStatus(long id, String status) {
        jdbc.update("UPDATE sales SET status = ? WHERE id = ? AND status <> ?", status, id, status);
    }

    public void setBenchStrategy(long id, String strategy) {
        jdbc.update("UPDATE sales SET bench_strategy = ? WHERE id = ?", strategy, id);
    }
}
