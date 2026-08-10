package dev.queuex.payment;

import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Checkout and the money side of a reservation.
 *
 * Rules that keep money safe:
 *  - Every handler is idempotent, and an event is marked processed only in the same transaction
 *    as its effects. A crash anywhere just means the gateway retries and we redo the same thing.
 *  - A captured payment either wins the HOLD -> PAID compare-and-set, or is queued for refund in
 *    Postgres (REFUND_PENDING) before we answer 200. The refund worker then retries until done.
 *  - A refunded payment is never turned back into a sale.
 */
@Service
public class PaymentService {
    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final RedisOps redis;
    private final Scripts scripts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final GatewayClient gateway;
    private final SaleService sales;
    private final QueueXProperties props;
    private final QueueXMetrics metrics;

    public PaymentService(RedisOps redis, Scripts scripts, JdbcTemplate jdbc, TransactionTemplate tx,
                          GatewayClient gateway, SaleService sales, QueueXProperties props, QueueXMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.jdbc = jdbc;
        this.tx = tx;
        this.gateway = gateway;
        this.sales = sales;
        this.props = props;
        this.metrics = metrics;
    }

    public record Intent(String paymentId, String reservationId, long saleId, long userId, long amountPaise, String status) {}

    // ------------------------------------------------------------------ checkout

    public Map<String, Object> checkout(long saleId, long userId, String rid) {
        Sale sale = sales.require(saleId);
        Map<Object, Object> res = reservation(saleId, rid, userId);
        String status = (String) res.get("status");
        if (!"HOLD".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_HOLDING", "This reservation is " + status,
                    Map.of("status", status), null);
        }
        long expiresAt = Long.parseLong((String) res.get("expires_at"));
        Optional<Intent> existing = intentByReservation(rid);
        if (existing.isEmpty() && expiresAt - redis.nowMs() < props.payments().minSecondsToPay() * 1000L) {
            throw new ApiException(HttpStatus.CONFLICT, "HOLD_EXPIRING", "Too little time left to pay safely");
        }
        Intent intent = existing.orElseGet(() -> {
            long amount = sale.pricePaise(); // always the server's price, never the client's
            GatewayClient.GatewayPayment gp;
            try {
                gp = gateway.create(rid, amount);
            } catch (GatewayClient.GatewayException e) {
                log.warn("Gateway create failed for {}: {}", rid, e.getMessage());
                throw ApiException.retryLater("GATEWAY_UNAVAILABLE", "Payment provider is slow, please retry", 2);
            }
            jdbc.update("""
                    INSERT INTO payment_intents (payment_id, reservation_id, sale_id, user_id, amount_paise)
                    VALUES (?, ?::uuid, ?, ?, ?) ON CONFLICT DO NOTHING""", gp.id(), rid, saleId, userId, amount);
            return intentByReservation(rid).orElseThrow();
        });
        if ("FAILED".equals(intent.status())) {
            // the buyer is retrying a failed payment: the gateway accepts a new attempt on the same payment
            jdbc.update("UPDATE payment_intents SET status = 'CREATED' WHERE payment_id = ?", intent.paymentId());
        }
        redis.template().opsForHash().put(Keys.res(saleId, rid), "payment_intent", intent.paymentId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paymentId", intent.paymentId());
        out.put("amountPaise", intent.amountPaise());
        out.put("expiresAtMs", expiresAt);
        out.put("payUrl", "/gateway/v1/payments/" + intent.paymentId() + "/pay");
        return out;
    }

    public Map<String, Object> status(long saleId, long userId, String rid) {
        Map<Object, Object> res = reservation(saleId, rid, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reservationId", rid);
        out.put("status", res.get("status"));
        out.put("expiresAtMs", Long.parseLong((String) res.get("expires_at")));
        out.put("serverTimeMs", redis.nowMs());
        if (res.get("payment_id") != null) out.put("paymentId", res.get("payment_id"));
        intentByReservation(rid).ifPresent(i -> out.put("paymentStatus", i.status()));
        List<Map<String, Object>> refunds = jdbc.queryForList("""
                SELECT gateway_payment_id, status, refund_reason FROM payments
                WHERE reservation_id = ?::uuid AND status IN ('REFUND_PENDING', 'REFUNDED')""", rid);
        if (!refunds.isEmpty()) out.put("refunds", refunds);
        return out;
    }

    private Map<Object, Object> reservation(long saleId, String rid, long userId) {
        if (rid == null || !rid.matches("^[0-9a-f-]{36}$")) throw notFound();
        Map<Object, Object> res = redis.template().opsForHash().entries(Keys.res(saleId, rid));
        // someone else's reservation looks exactly like a missing one
        if (res.isEmpty() || !Long.toString(userId).equals(res.get("user"))) throw notFound();
        return res;
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RESERVATION_NOT_FOUND", "No such reservation");
    }

    // ------------------------------------------------------------------ gateway events

    public boolean alreadyProcessed(String eventId) {
        return eventId != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM webhook_events WHERE event_id = ?)", Boolean.class, eventId));
    }

    /**
     * A payment was captured. Called by the webhook and by the sweeper (when it asks the gateway
     * before expiring a hold). Safe to call any number of times.
     */
    public void onCaptured(String paymentId, long amount, Long capturedAtMs, String eventId) {
        Optional<String> existingStatus = paymentStatus(paymentId);
        if (existingStatus.isPresent()) {
            // Already recorded. Never resurrect a payment we decided to refund.
            markEvent(eventId, "payment.captured");
            return;
        }
        Optional<Intent> maybeIntent = intent(paymentId);
        if (maybeIntent.isEmpty()) {
            recordPayment(paymentId, null, null, amount, capturedAtMs, "REFUND_PENDING", "UNKNOWN_PAYMENT", eventId);
            return;
        }
        Intent intent = maybeIntent.get();
        if (amount != intent.amountPaise()) {
            recordPayment(paymentId, intent.reservationId(), intent.saleId(), amount, capturedAtMs,
                    "REFUND_PENDING", "AMOUNT_MISMATCH", eventId);
            return;
        }
        long saleId = intent.saleId();
        String rid = intent.reservationId();
        if (Boolean.TRUE.equals(redis.template().hasKey(Keys.recover(saleId)))) {
            throw ApiException.retryLater("RECOVERING", "Recovering, retry shortly", 5);
        }
        LuaResult r = transition(saleId, rid, "PAID", paymentId, false, "");
        int code = (int) r.code();
        if (code == -4) throw ApiException.retryLater("PAUSED", "Paused, retry shortly", 5);
        if (code == -1) {
            // Redis has no record. If Postgres has a live order, Redis lost data: let recovery
            // restore it and have the gateway retry. Otherwise the hold never durably existed.
            Integer live = jdbc.queryForObject("SELECT count(*) FROM orders WHERE reservation_id = ?::uuid "
                    + "AND status IN ('HELD', 'PAID')", Integer.class, rid);
            if (live != null && live > 0) {
                redis.template().opsForValue().set(Keys.recover(saleId), "1");
                throw ApiException.retryLater("RECOVERING", "Recovering, retry shortly", 5);
            }
        }
        if (code == 1 || code == 2) {
            recordPayment(paymentId, rid, saleId, amount, capturedAtMs, "CAPTURED", null, eventId);
        } else {
            String reason = code == -1 ? "RESERVATION_MISSING" : "LOST_TO_" + r.str(1);
            log.info("Payment {} for {} lost the race ({}), refunding", paymentId, rid, reason);
            recordPayment(paymentId, rid, saleId, amount, capturedAtMs, "REFUND_PENDING", reason, eventId);
        }
    }

    public void onFailed(String paymentId, String eventId) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE payment_intents SET status = 'FAILED' WHERE payment_id = ? AND status = 'CREATED'", paymentId);
            insertEvent(eventId, "payment.failed");
        });
    }

    public void onRefunded(String paymentId, long amount, String eventId) {
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("""
                    UPDATE payments SET status = 'REFUNDED', refunded_at = now(), updated_at = now()
                    WHERE gateway_payment_id = ? AND status <> 'REFUNDED'""", paymentId);
            if (n == 0) {
                // Refund event arrived before (or instead of) the capture: record it, it is final.
                Optional<Intent> intent = intent(paymentId);
                jdbc.update("""
                        INSERT INTO payments (gateway_payment_id, reservation_id, sale_id, amount_paise, status,
                                              refund_reason, refunded_at)
                        VALUES (?, ?::uuid, ?, ?, 'REFUNDED', 'REFUNDED_AT_GATEWAY', now())
                        ON CONFLICT (gateway_payment_id) DO NOTHING""",
                        paymentId, intent.map(Intent::reservationId).orElse(null),
                        intent.map(Intent::saleId).orElse(null), amount);
            }
            insertEvent(eventId, "refund.processed");
        });
    }

    /** Marks a captured payment for refund (used by the reconciler and the order writer). */
    public boolean requestRefund(String paymentId, String reason) {
        int n = jdbc.update("""
                UPDATE payments SET status = 'REFUND_PENDING', refund_reason = ?, updated_at = now()
                WHERE gateway_payment_id = ? AND status = 'CAPTURED'""", reason, paymentId);
        if (n > 0) metrics.refund(reason);
        return n > 0;
    }

    private void recordPayment(String paymentId, String rid, Long saleId, long amount, Long capturedAtMs,
                               String status, String reason, String eventId) {
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("""
                    INSERT INTO payments (gateway_payment_id, reservation_id, sale_id, amount_paise, status,
                                          refund_reason, captured_at)
                    VALUES (?, ?::uuid, ?, ?, ?, ?, ?) ON CONFLICT (gateway_payment_id) DO NOTHING""",
                    paymentId, rid, saleId, amount, status, reason,
                    Timestamp.from(java.time.Instant.ofEpochMilli(capturedAtMs == null ? System.currentTimeMillis() : capturedAtMs)));
            if (n > 0 && "REFUND_PENDING".equals(status)) metrics.refund(reason);
            insertEvent(eventId, "payment.captured");
        });
    }

    private void markEvent(String eventId, String type) {
        if (eventId != null) insertEvent(eventId, type);
    }

    private void insertEvent(String eventId, String type) {
        if (eventId == null) return;
        jdbc.update("INSERT INTO webhook_events (event_id, type) VALUES (?, ?) ON CONFLICT DO NOTHING", eventId, type);
    }

    public LuaResult transition(long saleId, String rid, String target, String paymentId, boolean requireDue, String reason) {
        return redis.run(scripts.transition, List.of(Keys.res(saleId, rid), Keys.stock(saleId), Keys.buyers(saleId),
                        Keys.holds(saleId), Keys.events(saleId), Keys.paused(saleId), Keys.stats(saleId)),
                target, rid, paymentId == null ? "" : paymentId, requireDue ? "1" : "0", reason == null ? "" : reason);
    }

    private Optional<String> paymentStatus(String paymentId) {
        return jdbc.queryForList("SELECT status FROM payments WHERE gateway_payment_id = ?", String.class, paymentId)
                .stream().findFirst();
    }

    public Optional<Intent> intent(String paymentId) {
        return jdbc.query("SELECT payment_id, reservation_id::text, sale_id, user_id, amount_paise, status "
                + "FROM payment_intents WHERE payment_id = ?", PaymentService::mapIntent, paymentId).stream().findFirst();
    }

    public Optional<Intent> intentByReservation(String rid) {
        return jdbc.query("SELECT payment_id, reservation_id::text, sale_id, user_id, amount_paise, status "
                + "FROM payment_intents WHERE reservation_id = ?::uuid", PaymentService::mapIntent, rid).stream().findFirst();
    }

    private static Intent mapIntent(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Intent(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getString(6));
    }
}
