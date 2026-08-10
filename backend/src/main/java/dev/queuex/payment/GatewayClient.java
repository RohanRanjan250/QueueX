package dev.queuex.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.queuex.config.QueueXProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Client for the payment gateway. Every mutating call carries an Idempotency-Key derived from
 * our own ids, so retrying after a timeout can never create a second payment or refund.
 */
@Component
public class GatewayClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final ObjectMapper json;
    private final String base;
    private final String apiKey;

    public GatewayClient(ObjectMapper json, QueueXProperties props) {
        this.json = json;
        this.base = props.gatewayUrl().replaceAll("/+$", "");
        this.apiKey = props.gatewayApiKey();
    }

    public record GatewayPayment(String id, String status, long amount, String reference, Long capturedAt) {}

    public static class GatewayException extends RuntimeException {
        public GatewayException(String message, Throwable cause) { super(message, cause); }
    }

    public GatewayPayment create(String reservationId, long amountPaise) {
        return send("POST", "/v1/payments", "pay-" + reservationId,
                Map.of("amount", amountPaise, "currency", "INR", "reference", reservationId), Duration.ofSeconds(3));
    }

    public GatewayPayment get(String paymentId, Duration timeout) {
        return send("GET", "/v1/payments/" + paymentId, null, null, timeout);
    }

    public GatewayPayment refund(String paymentId) {
        return send("POST", "/v1/payments/" + paymentId + "/refund", "refund-" + paymentId, Map.of(), Duration.ofSeconds(3));
    }

    private GatewayPayment send(String method, String path, String idemKey, Object body, Duration timeout) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json");
            if (idemKey != null) b.header("Idempotency-Key", idemKey);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) {
                throw new GatewayException("gateway " + method + " " + path + " -> " + res.statusCode(), null);
            }
            JsonNode n = json.readTree(res.body());
            return new GatewayPayment(n.path("id").asText(), n.path("status").asText(), n.path("amount").asLong(),
                    n.path("reference").asText(null), n.hasNonNull("captured_at") ? n.get("captured_at").asLong() : null);
        } catch (IOException e) {
            throw new GatewayException("gateway " + method + " " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GatewayException("interrupted", e);
        }
    }
}
