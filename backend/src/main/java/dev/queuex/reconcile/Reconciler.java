package dev.queuex.reconcile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.queuex.payment.PaymentService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Trust, but verify. Checks invariants I1-I5 against both stores and publishes
 * queuex_invariant_violations, which must stay at 0.
 *
 * It also heals the one case that can be fixed safely and automatically: a captured payment
 * whose reservation did not end up PAID with that payment is queued for refund.
 */
@Component
public class Reconciler {
    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);

    private final RedisOps redis;
    private final JdbcTemplate jdbc;
    private final SaleService sales;
    private final PaymentService payments;
    private final ObjectMapper json;

    public Reconciler(RedisOps redis, JdbcTemplate jdbc, SaleService sales, PaymentService payments, ObjectMapper json) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.sales = sales;
        this.payments = payments;
        this.json = json;
    }

    public record Check(String invariant, String name, boolean ok, String detail) {}

    public record Report(long saleId, long atMs, int violations, int healed, List<Check> checks) {}

    /** From the last stored report, so every instance (not only the leader) exports the same value. */
    public int lastViolations(long saleId) {
        String cached = redis.template().opsForValue().get(Keys.reconcileReport(saleId));
        if (cached == null) return 0;
        try {
            return json.readTree(cached).path("violations").asInt();
        } catch (JsonProcessingException e) {
            return 0;
        }
    }

    public Report run(long saleId) {
        Sale sale = sales.require(saleId);
        List<Check> checks = new ArrayList<>();
        var t = redis.template();
        int initial = sale.initialStock();
        boolean recovering = Boolean.TRUE.equals(t.hasKey(Keys.recover(saleId))) || Boolean.TRUE.equals(t.hasKey(Keys.paused(saleId)));

        // ---- I1: no oversell
        String stockRaw = t.opsForValue().get(Keys.stock(saleId));
        long buyers = t.opsForHash().size(Keys.buyers(saleId));
        if (stockRaw == null || recovering) {
            checks.add(new Check("I1", "redis stock + live = initial", true, "skipped: recovering or not initialised"));
        } else {
            long stock = Long.parseLong(stockRaw);
            boolean ok = stock >= 0 && stock + buyers == initial;
            checks.add(new Check("I1", "redis stock + live = initial", ok,
                    "stock=" + stock + " live=" + buyers + " initial=" + initial));
        }
        Map<String, Object> ledger = jdbc.queryForMap("SELECT live, capacity FROM sale_ledger WHERE sale_id = ?", saleId);
        long pgLive = count("SELECT count(*) FROM orders WHERE sale_id = ? AND status IN ('HELD', 'PAID')", saleId);
        long ledgerLive = ((Number) ledger.get("live")).longValue();
        checks.add(new Check("I1", "postgres live orders <= stock", pgLive <= initial && pgLive == ledgerLive,
                "orders=" + pgLive + " ledger=" + ledgerLive + " capacity=" + ledger.get("capacity")));
        long backlog = redis.streamBacklog(Keys.events(saleId), Keys.EVENTS_GROUP);
        if (backlog == 0 && !recovering) {
            checks.add(new Check("I1", "redis live = postgres live", buyers == pgLive,
                    "redis=" + buyers + " postgres=" + pgLive));
        } else {
            checks.add(new Check("I1", "redis live = postgres live", true, "skipped: stream backlog " + backlog));
        }

        // ---- I2: no double charge
        long doubles = count("SELECT count(*) FROM (SELECT reservation_id FROM payments WHERE sale_id = ? "
                + "AND status = 'CAPTURED' GROUP BY reservation_id HAVING count(*) > 1) x", saleId);
        checks.add(new Check("I2", "one kept payment per reservation", doubles == 0, doubles + " reservations"));

        // ---- I3: one per customer
        long dupUsers = count("SELECT count(*) FROM (SELECT user_id FROM orders WHERE sale_id = ? "
                + "AND status IN ('HELD', 'PAID') GROUP BY user_id HAVING count(*) > 1) x", saleId);
        checks.add(new Check("I3", "one live order per user", dupUsers == 0, dupUsers + " users"));

        // ---- I4: no lost sale (heal first, then check what is left)
        int healed = healCapturedPayments(saleId);
        long orphanPayments = count("""
                SELECT count(*) FROM payments p WHERE p.sale_id = ? AND p.status = 'CAPTURED'
                  AND p.created_at < now() - interval '5 minutes'
                  AND NOT EXISTS (SELECT 1 FROM orders o WHERE o.reservation_id = p.reservation_id
                                  AND o.status = 'PAID' AND o.payment_id = p.gateway_payment_id)""", saleId);
        checks.add(new Check("I4", "captured payments end PAID or refunded", orphanPayments == 0,
                orphanPayments + " payments older than 5 min without a PAID order"));
        long unpaidOrders = count("""
                SELECT count(*) FROM orders o WHERE o.sale_id = ? AND o.status = 'PAID'
                  AND o.paid_at < now() - interval '1 minute'
                  AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.gateway_payment_id = o.payment_id
                                  AND p.status = 'CAPTURED')""", saleId);
        checks.add(new Check("I4", "PAID orders have a captured payment", unpaidOrders == 0, unpaidOrders + " orders"));
        long stuckRefunds = count("SELECT count(*) FROM payments WHERE sale_id = ? AND status = 'REFUND_PENDING' "
                + "AND created_at < now() - interval '10 minutes'", saleId);
        checks.add(new Check("I4", "refunds complete within 10 min", stuckRefunds == 0, stuckRefunds + " stuck"));

        // ---- I5: fairness
        long unfair = count("SELECT count(*) FROM admissions WHERE sale_id = ? AND position > serving_at_admit", saleId);
        checks.add(new Check("I5", "admitted only when position <= serving", unfair == 0, unfair + " admissions"));

        // ---- operational
        long dead = count("SELECT count(*) FROM stream_dead_letters WHERE stream IN (?, ?)",
                Keys.events(saleId), Keys.qevents(saleId));
        checks.add(new Check("OPS", "no dead-lettered stream entries", dead == 0, dead + " entries"));

        int violations = (int) checks.stream().filter(c -> !c.ok()).count();
        Report report = new Report(saleId, System.currentTimeMillis(), violations, healed, checks);
        try {
            t.opsForValue().set(Keys.reconcileReport(saleId), json.writeValueAsString(report), Duration.ofHours(24));
        } catch (JsonProcessingException ignored) {
            // report is still returned
        }
        if (violations > 0) {
            checks.stream().filter(c -> !c.ok()).forEach(c ->
                    log.error("INVARIANT VIOLATION sale={} {} {}: {}", saleId, c.invariant(), c.name(), c.detail()));
        }
        return report;
    }

    /**
     * Captured payments older than 60 s that are not the winning payment of a PAID reservation in
     * Redis are refunded. If Redis says PAID with this payment, it is just stream lag: leave it.
     */
    private int healCapturedPayments(long saleId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.gateway_payment_id, p.reservation_id::text AS rid FROM payments p
                WHERE p.sale_id = ? AND p.status = 'CAPTURED' AND p.created_at < now() - interval '60 seconds'
                  AND NOT EXISTS (SELECT 1 FROM orders o WHERE o.reservation_id = p.reservation_id
                                  AND o.status = 'PAID' AND o.payment_id = p.gateway_payment_id)
                LIMIT 100""", saleId);
        int healed = 0;
        for (Map<String, Object> row : rows) {
            String paymentId = (String) row.get("gateway_payment_id");
            String rid = (String) row.get("rid");
            Map<Object, Object> res = rid == null ? Map.of() : redis.template().opsForHash().entries(Keys.res(saleId, rid));
            boolean winning = "PAID".equals(res.get("status")) && paymentId.equals(res.get("payment_id"));
            if (!winning && payments.requestRefund(paymentId, "RECONCILED_" + res.getOrDefault("status", "MISSING"))) {
                log.warn("Reconciler queued refund for {} (reservation {} is {})", paymentId, rid, res.get("status"));
                healed++;
            }
        }
        return healed;
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
