package dev.queuex.recovery;

import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.payment.PaymentService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

/**
 * Rebuilds a sale's Redis state after Redis restarted (AOF everysec can lose ~1 s of writes) or
 * lost its data entirely.
 *
 * Detection: every instance watches Redis's run_id and checks the sale keys exist. On a change it
 * sets paused:{s} (all hot-path scripts refuse while it is set) and recover:{s}. Whichever
 * instance gets the recovery lock rebuilds, then clears both flags.
 *
 * Rebuild: take the union of reservations in Redis and Postgres and merge each one by precedence
 * VOID > PAID > EXPIRED > HOLD (a capture recorded in Postgres counts as PAID). Then enforce the
 * invariants: at most one live reservation per user and at most initial_stock live in total;
 * excess holds (newest first) are voided, never oversold. Stock = initial - live.
 */
@Component
public class RecoveryService {
    private static final Logger log = LoggerFactory.getLogger(RecoveryService.class);
    private static final Map<String, Integer> RANK = Map.of("HOLD", 1, "EXPIRED", 2, "PAID", 3, "VOID", 4);

    private final RedisOps redis;
    private final Scripts scripts;
    private final JdbcTemplate jdbc;
    private final SaleService sales;
    private final PaymentService payments;
    private final QueueXMetrics metrics;
    private volatile String lastRunId;

    public RecoveryService(RedisOps redis, Scripts scripts, JdbcTemplate jdbc, SaleService sales,
                           PaymentService payments, QueueXMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.jdbc = jdbc;
        this.sales = sales;
        this.payments = payments;
        this.metrics = metrics;
    }

    // ------------------------------------------------------------------ detection

    public void checkHealth(List<Sale> active) {
        String runId = redis.runId();
        var t = redis.template();
        if (lastRunId != null && runId != null && !lastRunId.equals(runId)) {
            log.warn("Redis restarted (run_id {} -> {}): pausing {} sales for recovery", lastRunId, runId, active.size());
            for (Sale s : active) flag(s.id());
            metrics.recovery("redis_restart");
        }
        if (runId != null) lastRunId = runId;
        for (Sale s : active) {
            if (!Boolean.TRUE.equals(t.hasKey(Keys.sale(s.id()))) || !Boolean.TRUE.equals(t.hasKey(Keys.stock(s.id())))) {
                if (!Boolean.TRUE.equals(t.hasKey(Keys.recover(s.id())))) {
                    log.warn("Sale {} state missing in Redis: scheduling recovery", s.id());
                    metrics.recovery("state_missing");
                }
                flag(s.id());
            }
        }
    }

    public void flag(long saleId) {
        var ops = redis.template().opsForValue();
        ops.set(Keys.paused(saleId), "1");
        ops.set(Keys.recover(saleId), "1");
    }

    public void runPending(List<Sale> active) {
        for (Sale s : active) {
            if (Boolean.TRUE.equals(redis.template().hasKey(Keys.recover(s.id())))) tryRecover(s.id());
        }
    }

    public boolean tryRecover(long saleId) {
        String owner = UUID.randomUUID().toString();
        String lock = Keys.recoveryLock(saleId);
        if (!Boolean.TRUE.equals(redis.template().opsForValue().setIfAbsent(lock, owner, Duration.ofMinutes(2)))) return false;
        try {
            recover(saleId);
            return true;
        } finally {
            redis.template().execute(scripts.lockRelease, List.of(lock), owner);
        }
    }

    // ------------------------------------------------------------------ rebuild

    record Res(String rid, long user, long amount, long expiresAt, long createdAt, String status, String paymentId) {
        Res with(String newStatus, String newPayment) {
            return new Res(rid, user, amount, expiresAt, createdAt, newStatus, newPayment);
        }
        boolean live() { return "HOLD".equals(status) || "PAID".equals(status); }
    }

    public Map<String, Object> recover(long saleId) {
        long started = System.currentTimeMillis();
        Sale sale = sales.require(saleId);
        var t = redis.template();
        t.opsForValue().set(Keys.paused(saleId), "1");

        t.opsForHash().putAll(Keys.sale(saleId), SaleService.saleHash(sale));
        redis.ensureGroup(Keys.events(saleId), Keys.EVENTS_GROUP);
        redis.ensureGroup(Keys.qevents(saleId), Keys.QEVENTS_GROUP);

        // 1. what Redis still has
        Map<String, Res> fromRedis = new HashMap<>();
        String prefix = "res:" + Keys.tag(saleId) + ":";
        for (String key : redis.scan(Keys.resPattern(saleId))) {
            Map<Object, Object> h = t.opsForHash().entries(key);
            if (h.isEmpty() || h.get("status") == null) continue;
            String rid = key.substring(prefix.length());
            fromRedis.put(rid, new Res(rid, num(h.get("user")), num(h.get("amount")), num(h.get("expires_at")),
                    num(h.get("created_at")), (String) h.get("status"), (String) h.get("payment_id")));
        }

        // 2. what Postgres has
        Map<String, Res> fromPg = new HashMap<>();
        jdbc.query("""
                SELECT reservation_id::text, user_id, amount_paise, (extract(epoch FROM expires_at) * 1000)::bigint,
                       (extract(epoch FROM created_at) * 1000)::bigint, status, payment_id
                FROM orders WHERE sale_id = ?""", rs -> {
            String st = rs.getString(6);
            fromPg.put(rs.getString(1), new Res(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                    rs.getLong(5), "HELD".equals(st) ? "HOLD" : st, rs.getString(7)));
        }, saleId);
        Map<String, String> captured = new HashMap<>();
        jdbc.query("SELECT reservation_id::text, gateway_payment_id FROM payments WHERE sale_id = ? AND status = 'CAPTURED' "
                + "AND reservation_id IS NOT NULL", rs -> { captured.put(rs.getString(1), rs.getString(2)); }, saleId);

        // 3. merge each reservation by precedence
        Set<String> all = new HashSet<>(fromRedis.keySet());
        all.addAll(fromPg.keySet());
        Map<String, Res> merged = new HashMap<>();
        List<Res> emitPaid = new ArrayList<>();
        for (String rid : all) {
            Res r = fromRedis.get(rid), p = fromPg.get(rid);
            Res base = r != null ? r : p;
            String status = base.status();
            String paymentId = base.paymentId();
            if (r != null && p != null && rank(p.status()) > rank(status)) {
                status = p.status();
                if (p.paymentId() != null) paymentId = p.paymentId();
            }
            if (captured.containsKey(rid) && rank("PAID") > rank(status)) {
                status = "PAID";
                paymentId = captured.get(rid);
                if (p == null || !"PAID".equals(p.status())) emitPaid.add(base.with("PAID", paymentId));
            }
            merged.put(rid, base.with(status, paymentId));
        }

        // 4. enforce one live per user, then capacity
        List<Res> voids = new ArrayList<>();
        Map<Long, List<Res>> liveByUser = new HashMap<>();
        merged.values().stream().filter(Res::live).forEach(r -> liveByUser.computeIfAbsent(r.user(), k -> new ArrayList<>()).add(r));
        Comparator<Res> keepFirst = Comparator.comparing((Res r) -> "PAID".equals(r.status()) ? 0 : 1)
                .thenComparingLong(Res::createdAt);
        for (List<Res> l : liveByUser.values()) {
            if (l.size() < 2) continue;
            l.sort(keepFirst);
            for (Res extra : l.subList(1, l.size())) voids.add(voidIt(merged, extra, "RECOVERY_DUPLICATE_USER"));
        }
        List<Res> live = new ArrayList<>(merged.values().stream().filter(Res::live).toList());
        if (live.size() > sale.initialStock()) {
            live.sort(keepFirst);
            for (Res extra : new ArrayList<>(live.subList(sale.initialStock(), live.size()))) {
                voids.add(voidIt(merged, extra, "RECOVERY_CAPACITY"));
            }
            live = live.subList(0, sale.initialStock());
        }

        // 5. write it back
        t.delete(List.of(Keys.buyers(saleId), Keys.holds(saleId)));
        long paid = 0;
        for (Res r : merged.values()) {
            Map<String, String> h = new HashMap<>();
            h.put("user", Long.toString(r.user()));
            h.put("status", r.status());
            h.put("expires_at", Long.toString(r.expiresAt()));
            h.put("created_at", Long.toString(r.createdAt()));
            h.put("amount", Long.toString(r.amount()));
            if (r.paymentId() != null) h.put("payment_id", r.paymentId());
            t.opsForHash().putAll(Keys.res(saleId, r.rid()), h);
            if (r.live()) {
                t.opsForHash().put(Keys.buyers(saleId), Long.toString(r.user()), r.rid() + "|" + r.expiresAt());
                if ("HOLD".equals(r.status())) t.opsForZSet().add(Keys.holds(saleId), r.rid(), r.expiresAt());
                else paid++;
            }
        }
        long stock = sale.initialStock() - live.size();
        t.opsForValue().set(Keys.stock(saleId), Long.toString(stock));
        t.opsForHash().put(Keys.stats(saleId), "paid", Long.toString(paid));

        // Postgres learns about decisions made here through the same ordered stream.
        for (Res r : emitPaid) emit(saleId, r, "PAID", "RECOVERY");
        for (Res r : voids) {
            emit(saleId, r, "VOID", r.paymentId() == null ? "RECOVERY" : "RECOVERY_PAID");
            if (r.paymentId() != null) payments.requestRefund(r.paymentId(), "VOIDED_RECOVERY");
        }

        // 6. queue: never hand out a position twice, never move serving backwards
        Long pgMaxPos = jdbc.queryForObject("SELECT max(position) FROM queue_entries WHERE sale_id = ?", Long.class, saleId);
        long seq = Math.max(num(t.opsForValue().get(Keys.seq(saleId))), pgMaxPos == null ? 0 : pgMaxPos);
        t.opsForValue().set(Keys.seq(saleId), Long.toString(seq));
        Long pgMaxServing = jdbc.queryForObject("SELECT max(serving_at_admit) FROM admissions WHERE sale_id = ?", Long.class, saleId);
        long serving = Math.max(num(t.opsForValue().get(Keys.serving(saleId))), pgMaxServing == null ? 0 : pgMaxServing);
        t.opsForValue().set(Keys.serving(saleId), Long.toString(serving));
        restorePositions(saleId);

        if (stock > 0 || live.size() > paid) t.delete(Keys.soldout(saleId));
        t.delete(List.of(Keys.recover(saleId), Keys.paused(saleId)));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("saleId", saleId);
        summary.put("reservations", merged.size());
        summary.put("live", live.size());
        summary.put("stock", stock);
        summary.put("restoredFromPostgres", all.size() - fromRedis.size());
        summary.put("voided", voids.size());
        summary.put("markedPaid", emitPaid.size());
        summary.put("tookMs", System.currentTimeMillis() - started);
        log.warn("Recovered sale {}: {}", saleId, summary);
        return summary;
    }

    private Res voidIt(Map<String, Res> merged, Res r, String reason) {
        log.error("Recovery voiding reservation {} of user {} ({})", r.rid(), r.user(), reason);
        metrics.backstopVoid(reason);
        Res v = r.with("VOID", r.paymentId());
        merged.put(r.rid(), v);
        return v;
    }

    private void emit(long saleId, Res r, String type, String reason) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("type", type);
        f.put("rid", r.rid());
        f.put("user", Long.toString(r.user()));
        f.put("payment_id", r.paymentId() == null ? "" : r.paymentId());
        f.put("reason", reason);
        f.put("amount", Long.toString(r.amount()));
        f.put("expires_at", Long.toString(r.expiresAt()));
        f.put("at", Long.toString(System.currentTimeMillis()));
        redis.template().opsForStream().add(Keys.events(saleId), f);
    }

    private void restorePositions(long saleId) {
        String key = Keys.pos(saleId);
        List<long[]> batch = new ArrayList<>(1000);
        jdbc.query("SELECT user_id, position FROM queue_entries WHERE sale_id = ?", rs -> {
            batch.add(new long[]{rs.getLong(1), rs.getLong(2)});
            if (batch.size() == 1000) { hsetnx(key, batch); batch.clear(); }
        }, saleId);
        if (!batch.isEmpty()) hsetnx(key, batch);
    }

    private void hsetnx(String key, List<long[]> entries) {
        redis.template().executePipelined((RedisCallback<Object>) c -> {
            StringRedisConnection s = (StringRedisConnection) c;
            for (long[] e : entries) s.hSetNX(key, Long.toString(e[0]), Long.toString(e[1]));
            return null;
        });
    }

    private static int rank(String status) { return RANK.getOrDefault(status, 0); }

    private static long num(Object o) {
        if (o == null) return 0;
        String s = o.toString();
        return s.isEmpty() ? 0 : Long.parseLong(s);
    }
}
