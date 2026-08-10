package dev.queuex.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.queuex.common.Hmac;
import dev.queuex.config.QueueXProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Gateway webhooks. Signature = hex(HMAC-SHA256(secret, timestamp + "." + rawBody)).
 * Stale timestamps are rejected so a captured request cannot be replayed later.
 * Anything other than 2xx makes the gateway retry, which is always safe here.
 */
@RestController
public class WebhookController {
    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final PaymentService payments;
    private final ObjectMapper json;
    private final QueueXProperties props;

    public WebhookController(PaymentService payments, ObjectMapper json, QueueXProperties props) {
        this.payments = payments;
        this.json = json;
        this.props = props;
    }

    @PostMapping("/api/webhooks/payments")
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = "X-Gateway-Timestamp", required = false) String ts,
            @RequestHeader(value = "X-Gateway-Signature", required = false) String sig,
            @RequestBody byte[] body) throws IOException {
        if (!validSignature(ts, sig, body)) {
            log.warn("Rejected webhook with bad signature or timestamp");
            return ResponseEntity.status(401).body(Map.of("error", "BAD_SIGNATURE"));
        }
        JsonNode e = json.readTree(body);
        String eventId = e.path("event_id").asText(null);
        String type = e.path("type").asText("");
        String paymentId = e.path("payment_id").asText(null);
        if (eventId == null || paymentId == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "BAD_EVENT"));
        }
        if (payments.alreadyProcessed(eventId)) return ResponseEntity.ok(Map.of("status", "duplicate"));

        long amount = e.path("amount").asLong();
        switch (type) {
            case "payment.captured" -> payments.onCaptured(paymentId, amount,
                    e.hasNonNull("captured_at") ? e.get("captured_at").asLong() : null, eventId);
            case "payment.failed" -> payments.onFailed(paymentId, eventId);
            case "refund.processed" -> payments.onRefunded(paymentId, amount, eventId);
            default -> log.info("Ignoring webhook type {}", type);
        }
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    private boolean validSignature(String ts, String sig, byte[] body) {
        if (ts == null || sig == null || !ts.matches("\\d{1,13}")) return false;
        long age = Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(ts));
        if (age > props.payments().webhookToleranceSeconds()) return false;
        String expected = Hmac.sha256Hex(props.webhookSecret(), ts + "." + new String(body, StandardCharsets.UTF_8));
        return Hmac.equals(expected, sig.trim().toLowerCase());
    }
}
