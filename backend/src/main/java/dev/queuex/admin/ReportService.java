package dev.queuex.admin;

import dev.queuex.metrics.StatsService;
import dev.queuex.reconcile.Reconciler;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The post-sale report: what sold, how fast, how fair, and whether every invariant held. */
@Service
public class ReportService {
    private final SaleService sales;
    private final JdbcTemplate jdbc;
    private final RedisOps redis;
    private final Reconciler reconciler;
    private final StatsService stats;

    public ReportService(SaleService sales, JdbcTemplate jdbc, RedisOps redis, Reconciler reconciler, StatsService stats) {
        this.sales = sales;
        this.jdbc = jdbc;
        this.redis = redis;
        this.reconciler = reconciler;
        this.stats = stats;
    }

    public Map<String, Object> report(long saleId) {
        Sale sale = sales.require(saleId);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sale", Map.of("id", sale.id(), "name", sale.name(), "initialStock", sale.initialStock(),
                "pricePaise", sale.pricePaise(), "startsAtMs", sale.startsAt().toEpochMilli(), "status", sale.status()));

        Object soldOutAt = redis.template().opsForHash().get(Keys.sale(saleId), "soldout_at_ms");
        if (soldOutAt != null) {
            long at = Long.parseLong(soldOutAt.toString());
            r.put("soldOutAtMs", at);
            r.put("timeToSellOutMs", at - sale.startsAt().toEpochMilli());
        }
        r.put("orders", groupCount("SELECT status, count(*) FROM orders WHERE sale_id = ? GROUP BY status", saleId));
        r.put("payments", groupCount("SELECT status, count(*) FROM payments WHERE sale_id = ? GROUP BY status", saleId));
        r.put("refundReasons", groupCount("SELECT coalesce(refund_reason, '-'), count(*) FROM payments "
                + "WHERE sale_id = ? AND status <> 'CAPTURED' GROUP BY 1", saleId));
        r.put("revenuePaise", jdbc.queryForObject("SELECT coalesce(sum(amount_paise), 0) FROM payments "
                + "WHERE sale_id = ? AND status = 'CAPTURED'", Long.class, saleId));

        Map<String, Object> q = new LinkedHashMap<>();
        Long joined = jdbc.queryForObject("SELECT count(*) FROM queue_entries WHERE sale_id = ?", Long.class, saleId);
        Long admitted = jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM admissions WHERE sale_id = ?", Long.class, saleId);
        Long unfair = jdbc.queryForObject("SELECT count(*) FROM admissions WHERE sale_id = ? AND position > serving_at_admit",
                Long.class, saleId);
        Long total = jdbc.queryForObject("SELECT count(*) FROM admissions WHERE sale_id = ?", Long.class, saleId);
        q.put("joined", joined);
        q.put("admittedUsers", admitted);
        q.put("admissionsInOrderPct", total == null || total == 0 ? 100.0 : 100.0 * (total - unfair) / total);
        r.put("queue", q);

        r.put("live", stats.stats(saleId));
        r.put("invariants", reconciler.run(saleId));
        return r;
    }

    private Map<String, Long> groupCount(String sql, long saleId) {
        Map<String, Long> m = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(sql, saleId);
        for (Map<String, Object> row : rows) {
            var it = row.values().iterator();
            m.put(String.valueOf(it.next()), ((Number) it.next()).longValue());
        }
        return m;
    }
}
