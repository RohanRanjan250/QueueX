package dev.queuex.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Refund outbox. A refund is first written as REFUND_PENDING in Postgres, then this worker calls
 * the gateway (idempotently) until it succeeds, backing off on failures. A crash at any point
 * loses nothing: the row is still pending and is picked up again.
 */
@Component
public class RefundWorker {
    private static final Logger log = LoggerFactory.getLogger(RefundWorker.class);
    private final JdbcTemplate jdbc;
    private final GatewayClient gateway;

    public RefundWorker(JdbcTemplate jdbc, GatewayClient gateway) {
        this.jdbc = jdbc;
        this.gateway = gateway;
    }

    public int runOnce() {
        List<String> due = jdbc.queryForList("""
                SELECT gateway_payment_id FROM payments
                WHERE status = 'REFUND_PENDING'
                  AND updated_at < now() - make_interval(secs => least(60, refund_attempts * 2))
                ORDER BY updated_at LIMIT 50""", String.class);
        int done = 0;
        for (String paymentId : due) {
            try {
                gateway.refund(paymentId);
                jdbc.update("""
                        UPDATE payments SET status = 'REFUNDED', refunded_at = now(), updated_at = now()
                        WHERE gateway_payment_id = ? AND status = 'REFUND_PENDING'""", paymentId);
                done++;
            } catch (RuntimeException e) {
                log.warn("Refund of {} failed, will retry: {}", paymentId, e.getMessage());
                jdbc.update("UPDATE payments SET refund_attempts = refund_attempts + 1, updated_at = now() "
                        + "WHERE gateway_payment_id = ?", paymentId);
            }
        }
        return done;
    }
}
