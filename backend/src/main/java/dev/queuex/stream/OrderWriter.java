package dev.queuex.stream;

import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.payment.PaymentService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Writes reservation events into Postgres orders, and enforces the durable backstop:
 * a live order must claim a slot in sale_ledger, whose CHECK caps live orders at stock.
 * If Redis ever hands out a unit Postgres cannot back (only possible after a Redis crash),
 * that reservation is VOIDed (and refunded if paid) instead of overselling.
 */
@Component
public class OrderWriter extends FencedStreamWriter {
    private static final Logger log = LoggerFactory.getLogger(OrderWriter.class);
    private final PaymentService payments;

    public OrderWriter(RedisOps redis, JdbcTemplate jdbc, TransactionTemplate tx, QueueXMetrics metrics,
                       PaymentService payments) {
        super(redis, jdbc, tx, metrics);
        this.payments = payments;
    }

    @Override protected String stream(long saleId) { return Keys.events(saleId); }
    @Override protected String group() { return Keys.EVENTS_GROUP; }
    @Override protected int batchSize() { return 100; }

    @Override
    protected void apply(long saleId, List<MapRecord<String, Object, Object>> batch, List<Runnable> afterCommit) {
        for (MapRecord<String, Object, Object> r : batch) {
            String type = field(r, "type");
            String rid = field(r, "rid");
            if (type == null || rid == null) continue;
            switch (type) {
                case "RESERVED" -> reserved(saleId, r, rid, afterCommit);
                case "PAID" -> paid(saleId, r, rid, afterCommit);
                case "EXPIRED" -> expired(saleId, rid);
                case "VOID" -> voided(saleId, r, rid, afterCommit);
                default -> log.warn("Unknown event type {} on sale {}", type, saleId);
            }
        }
    }

    private boolean insertOrder(long saleId, MapRecord<String, Object, Object> r, String rid, String status, String reason) {
        return jdbc.update("""
                INSERT INTO orders (reservation_id, sale_id, user_id, amount_paise, status, void_reason, expires_at)
                VALUES (?::uuid, ?, ?, ?, ?, ?, to_timestamp(? / 1000.0))
                ON CONFLICT DO NOTHING""",
                rid, saleId, Long.parseLong(field(r, "user")), Long.parseLong(field(r, "amount")),
                status, reason, Long.parseLong(field(r, "expires_at"))) == 1;
    }

    private String statusOf(String rid) {
        return jdbc.queryForList("SELECT status FROM orders WHERE reservation_id = ?::uuid FOR UPDATE", String.class, rid)
                .stream().findFirst().orElse(null);
    }

    private boolean claimSlot(long saleId) {
        return jdbc.update("UPDATE sale_ledger SET live = live + 1 WHERE sale_id = ? AND live < capacity", saleId) == 1;
    }

    private void releaseSlot(long saleId) {
        jdbc.update("UPDATE sale_ledger SET live = live - 1 WHERE sale_id = ? AND live > 0", saleId);
    }

    private void reserved(long saleId, MapRecord<String, Object, Object> r, String rid, List<Runnable> afterCommit) {
        if (insertOrder(saleId, r, rid, "HELD", null)) {
            if (!claimSlot(saleId)) voidOrder(saleId, rid, "CAPACITY", "HELD", null, afterCommit);
            return;
        }
        if (statusOf(rid) != null) return; // replay of an event we already wrote
        // The user already has a different live order: Redis and Postgres disagree.
        insertOrder(saleId, r, rid, "VOID", "DUPLICATE_USER");
        backstop(saleId, rid, "DUPLICATE_USER", afterCommit);
    }

    private void paid(long saleId, MapRecord<String, Object, Object> r, String rid, List<Runnable> afterCommit) {
        String paymentId = field(r, "payment_id");
        String status = statusOf(rid);
        if (status == null) {
            // RESERVED never reached us (lost in a crash). Create the order, still under the cap.
            if (insertOrder(saleId, r, rid, "HELD", null) && !claimSlot(saleId)) {
                voidOrder(saleId, rid, "CAPACITY", "HELD", paymentId, afterCommit);
                return;
            }
            status = statusOf(rid);
        }
        if ("HELD".equals(status)) {
            jdbc.update("UPDATE orders SET status = 'PAID', payment_id = ?, paid_at = now(), updated_at = now() "
                    + "WHERE reservation_id = ?::uuid", paymentId, rid);
        } else if ("VOID".equals(status) || "EXPIRED".equals(status)) {
            String reason = "ORDER_" + status;
            afterCommit.add(() -> payments.requestRefund(paymentId, reason));
        }
    }

    private void expired(long saleId, String rid) {
        int n = jdbc.update("UPDATE orders SET status = 'EXPIRED', updated_at = now() "
                + "WHERE reservation_id = ?::uuid AND status = 'HELD'", rid);
        if (n == 1) releaseSlot(saleId);
    }

    private void voided(long saleId, MapRecord<String, Object, Object> r, String rid, List<Runnable> afterCommit) {
        String status = statusOf(rid);
        String reason = field(r, "reason");
        if (status == null) {
            insertOrder(saleId, r, rid, "VOID", reason);
            return;
        }
        if ("HELD".equals(status) || "PAID".equals(status)) {
            jdbc.update("UPDATE orders SET status = 'VOID', void_reason = ?, updated_at = now() "
                    + "WHERE reservation_id = ?::uuid", reason, rid);
            releaseSlot(saleId);
            String paymentId = field(r, "payment_id");
            if (paymentId != null && !paymentId.isEmpty()) {
                afterCommit.add(() -> payments.requestRefund(paymentId, "VOIDED_" + reason));
            }
        }
    }

    private void voidOrder(long saleId, String rid, String reason, String fromStatus, String paymentId,
                           List<Runnable> afterCommit) {
        jdbc.update("UPDATE orders SET status = 'VOID', void_reason = ?, updated_at = now() WHERE reservation_id = ?::uuid",
                reason, rid);
        if (paymentId != null) afterCommit.add(() -> payments.requestRefund(paymentId, "VOIDED_" + reason));
        backstop(saleId, rid, reason, afterCommit);
    }

    /** Tell Redis the reservation is void and have recovery recompute stock from the truth. */
    private void backstop(long saleId, String rid, String reason, List<Runnable> afterCommit) {
        log.error("BACKSTOP: voiding reservation {} on sale {} ({})", rid, saleId, reason);
        metrics.backstopVoid(reason);
        afterCommit.add(() -> {
            payments.transition(saleId, rid, "VOID", "", false, reason);
            redis.template().opsForValue().set(Keys.recover(saleId), "1");
        });
    }
}
