package dev.queuex.auth;

import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user fixed-window limiter, per instance. Nginx limits per IP; this catches a single account
 * hammering the API from many IPs. Over the limit you get a fast 429 with Retry-After.
 */
@Component
public class RateLimiter {
    private final int limit;
    private final Map<Long, long[]> windows = new ConcurrentHashMap<>();

    public RateLimiter(QueueXProperties props) {
        this.limit = props.limits().perUserPerSecond();
    }

    public void check(long userId) {
        long sec = System.currentTimeMillis() / 1000;
        long[] w = windows.computeIfAbsent(userId, k -> new long[2]);
        boolean ok;
        synchronized (w) {
            if (w[0] != sec) { w[0] = sec; w[1] = 0; }
            ok = ++w[1] <= limit;
        }
        if (!ok) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Slow down", Map.of(), 1);
        }
    }

    public void cleanup() {
        long sec = System.currentTimeMillis() / 1000;
        windows.entrySet().removeIf(e -> e.getValue()[0] < sec - 5);
    }
}
