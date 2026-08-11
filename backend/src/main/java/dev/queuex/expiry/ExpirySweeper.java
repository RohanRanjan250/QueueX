package dev.queuex.expiry;

import dev.queuex.config.QueueXProperties;
import dev.queuex.payment.GatewayClient;
import dev.queuex.payment.PaymentService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Returns unpaid holds to stock. Reads a sorted set by expiry instead of relying on Redis key
 * expiry, whose notifications are fire-and-forget and can be lost.
 *
 * Before expiring, it checks whether the buyer actually paid:
 *  - a capture already recorded in Postgres (Redis lost the PAID transition in a crash) -> PAID;
 *  - an open payment at the gateway: captured -> PAID; still processing -> wait up to the grace
 *    period. A buyer who paid on time is never refunded just because the webhook was late.
 */
@Component
public class ExpirySweeper {
    private static final Logger log = LoggerFactory.getLogger(ExpirySweeper.class);

    private final RedisOps redis;
    private final JdbcTemplate jdbc;
    private final PaymentService payments;
    private final GatewayClient gateway;
    private final long graceMs;

    public ExpirySweeper(RedisOps redis, JdbcTemplate jdbc, PaymentService payments, GatewayClient gateway,
                         QueueXProperties props) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.payments = payments;
        this.gateway = gateway;
        this.graceMs = props.payments().processingGraceSeconds() * 1000L;
    }

    public int runOnce(long saleId) {
        if (Boolean.TRUE.equals(redis.template().hasKey(Keys.paused(saleId)))) return 0;
        long now = redis.nowMs();
        Set<ZSetOperations.TypedTuple<String>> due = redis.template().opsForZSet()
                .rangeByScoreWithScores(Keys.holds(saleId), Double.NEGATIVE_INFINITY, now, 0, 200);
        if (due == null || due.isEmpty()) return 0;

        String[] rids = due.stream().map(ZSetOperations.TypedTuple::getValue).toArray(String[]::new);
        Map<String, String> captured = pairs("SELECT reservation_id::text, gateway_payment_id FROM payments "
                + "WHERE reservation_id = ANY(?::uuid[]) AND status = 'CAPTURED'", rids);
        Map<String, String> intents = pairs("SELECT reservation_id::text, payment_id FROM payment_intents "
                + "WHERE reservation_id = ANY(?::uuid[]) AND status <> 'FAILED'", rids);

        int expired = 0;
        for (ZSetOperations.TypedTuple<String> t : due) {
            String rid = t.getValue();
            long expiresAt = t.getScore() == null ? 0 : t.getScore().longValue();
            try {
                if (captured.containsKey(rid)) {
                    log.warn("Hold {} has a recorded capture; restoring PAID", rid);
                    payments.transition(saleId, rid, "PAID", captured.get(rid), false, "");
                    continue;
                }
                String paymentId = intents.get(rid);
                if (paymentId != null && !settleWithGateway(paymentId, expiresAt, now)) continue;
                if (payments.transition(saleId, rid, "EXPIRED", "", true, "").code() == 1) expired++;
            } catch (RuntimeException e) {
                log.warn("Sweeping {} failed: {}", rid, e.toString());
            }
        }
        return expired;
    }

    /** Returns true if the hold may be expired now. */
    private boolean settleWithGateway(String paymentId, long expiresAt, long now) {
        boolean inGrace = now < expiresAt + graceMs;
        try {
            GatewayClient.GatewayPayment gp = gateway.get(paymentId, Duration.ofMillis(1500));
            switch (gp.status()) {
                case "captured" -> {
                    payments.onCaptured(gp.id(), gp.amount(), gp.capturedAt(), null);
                    return false;
                }
                case "processing" -> { return !inGrace; }
                default -> { return true; }
            }
        } catch (RuntimeException e) {
            return !inGrace; // gateway unreachable: wait out the grace period, then expire
        }
    }

    private Map<String, String> pairs(String sql, String[] rids) {
        Map<String, String> m = new HashMap<>();
        jdbc.query(sql, rs -> { m.put(rs.getString(1), rs.getString(2)); }, (Object) rids);
        return m;
    }

}
