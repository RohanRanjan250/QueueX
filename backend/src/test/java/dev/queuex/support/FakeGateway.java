package dev.queuex.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal in-process payment gateway: idempotent create, get, refund. Tests drive webhooks themselves. */
public class FakeGateway {
    public record Payment(String id, long amount, String reference, String status, Long capturedAt) {}

    private final HttpServer server;
    public final Map<String, Payment> payments = new ConcurrentHashMap<>();
    private final Map<String, String> byIdemKey = new ConcurrentHashMap<>();
    public final AtomicInteger refundCalls = new AtomicInteger();
    public volatile boolean failRefunds = false;

    public FakeGateway() throws IOException {
        server = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() { return "http://localhost:" + server.getAddress().getPort(); }

    public void setStatus(String id, String status) {
        payments.computeIfPresent(id, (k, p) -> new Payment(p.id(), p.amount(), p.reference(), status,
                "captured".equals(status) ? Long.valueOf(System.currentTimeMillis()) : p.capturedAt()));
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String idem = ex.getRequestHeaders().getFirst("Idempotency-Key");
        Matcher one = Pattern.compile("^/v1/payments/([^/]+)$").matcher(path);
        Matcher refund = Pattern.compile("^/v1/payments/([^/]+)/refund$").matcher(path);
        if (method.equals("POST") && path.equals("/v1/payments")) {
            String id = byIdemKey.computeIfAbsent(idem, k -> {
                String pid = "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                long amount = Long.parseLong(find(body, "\"amount\"\\s*:\\s*(\\d+)"));
                String ref = find(body, "\"reference\"\\s*:\\s*\"([^\"]+)\"");
                payments.put(pid, new Payment(pid, amount, ref, "created", null));
                return pid;
            });
            reply(ex, 200, json(payments.get(id)));
        } else if (method.equals("GET") && one.matches()) {
            Payment p = payments.get(one.group(1));
            reply(ex, p == null ? 404 : 200, p == null ? "{}" : json(p));
        } else if (method.equals("POST") && refund.matches()) {
            refundCalls.incrementAndGet();
            if (failRefunds) { reply(ex, 503, "{}"); return; }
            Payment p = payments.get(refund.group(1));
            if (p == null) { reply(ex, 404, "{}"); return; }
            setStatus(p.id(), "refunded");
            reply(ex, 200, json(payments.get(p.id())));
        } else {
            reply(ex, 404, "{}");
        }
    }

    private static String find(String body, String regex) {
        Matcher m = Pattern.compile(regex).matcher(body);
        return m.find() ? m.group(1) : null;
    }

    private static String json(Payment p) {
        return "{\"id\":\"" + p.id() + "\",\"amount\":" + p.amount() + ",\"reference\":\"" + p.reference()
                + "\",\"status\":\"" + p.status() + "\",\"captured_at\":" + p.capturedAt() + "}";
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
