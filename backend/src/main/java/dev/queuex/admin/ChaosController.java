package dev.queuex.admin;

import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.sale.SaleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Fault injection for the test environment. Every endpoint answers 404 unless chaos is enabled,
 * and strict-secrets mode refuses to start with chaos on.
 */
@RestController
@RequestMapping("/admin/chaos")
public class ChaosController {
    private static final Logger log = LoggerFactory.getLogger(ChaosController.class);

    private final QueueXProperties props;
    private final RedisOps redis;
    private final SaleService sales;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public ChaosController(QueueXProperties props, RedisOps redis, SaleService sales) {
        this.props = props;
        this.redis = redis;
        this.sales = sales;
    }

    private void enabled() {
        if (!props.chaosEnabled()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found");
    }

    /** Kill this instance hard (no graceful shutdown), like a crashed JVM. */
    @PostMapping("/kill-instance")
    public Map<String, Object> kill() {
        enabled();
        log.error("CHAOS: halting instance {}", props.instanceId());
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            Runtime.getRuntime().halt(137);
        });
        return Map.of("killed", props.instanceId());
    }

    /** Set gateway misbehaviour: latency, failures, duplicate / late / out-of-order webhooks, bad signatures. */
    @PostMapping("/gateway")
    public String gateway(@RequestBody String knobs) throws Exception {
        enabled();
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.gatewayUrl() + "/v1/chaos"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + props.gatewayApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(knobs)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
    }

    public record Latency(int latencyMs) {}

    /** Add (or with 0, remove) latency between the app and Postgres via Toxiproxy. */
    @PostMapping("/db-latency")
    public Map<String, Object> dbLatency(@RequestBody Latency body) throws Exception {
        enabled();
        if (props.toxiproxyUrl() == null || props.toxiproxyUrl().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "NO_TOXIPROXY", "QUEUEX_TOXIPROXY_URL is not set");
        }
        String base = props.toxiproxyUrl() + "/proxies/postgres/toxics";
        http.send(HttpRequest.newBuilder(URI.create(base + "/latency")).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        if (body.latencyMs() > 0) {
            String toxic = "{\"name\":\"latency\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":"
                    + body.latencyMs() + ",\"jitter\":" + body.latencyMs() / 10 + "}}";
            http.send(HttpRequest.newBuilder(URI.create(base)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(toxic)).build(), HttpResponse.BodyHandlers.discarding());
        }
        return Map.of("dbLatencyMs", body.latencyMs());
    }

    /** Wipe one sale's Redis state, as if Redis lost everything. Recovery should rebuild it from Postgres. */
    @PostMapping("/redis-wipe/{saleId}")
    public Map<String, Object> wipe(@PathVariable long saleId) {
        enabled();
        sales.require(saleId);
        List<String> keys = new ArrayList<>(redis.scan("*" + Keys.tag(saleId) + "*"));
        redis.deleteAll(keys);
        log.error("CHAOS: wiped {} Redis keys of sale {}", keys.size(), saleId);
        return Map.of("saleId", saleId, "deletedKeys", keys.size());
    }
}
