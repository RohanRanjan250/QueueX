package dev.queuex.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Counters and timers. Per-sale gauges are registered by StatsService. */
@Component
public class QueueXMetrics {
    private final MeterRegistry registry;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, Timer> timers = new ConcurrentHashMap<>();
    private final Counter servingHits;
    private final Timer joinLatency;

    public QueueXMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.servingHits = Counter.builder("queuex.serving.requests").register(registry);
        this.joinLatency = Timer.builder("queuex.join.latency").register(registry);
    }

    public MeterRegistry registry() { return registry; }

    public void servingHit() { servingHits.increment(); }

    public Timer joinLatency() { return joinLatency; }

    public Timer reserveLatency(String strategy) {
        return timers.computeIfAbsent(strategy, s -> Timer.builder("queuex.reserve.latency")
                .tag("strategy", s).register(registry));
    }

    public void reserveResult(String result) { count("queuex.reserve", "result", result); }

    public void refund(String reason) { count("queuex.refunds", "reason", reason); }

    public void backstopVoid(String reason) { count("queuex.backstop.voids", "reason", reason); }

    public void recovery(String trigger) { count("queuex.recoveries", "trigger", trigger); }

    public void shed(String where) { count("queuex.shed", "where", where); }

    public void deadLetter(String stream) { count("queuex.stream.dead.letters", "stream", stream); }

    private void count(String name, String tag, String value) {
        counters.computeIfAbsent(name + "|" + value,
                k -> Counter.builder(name).tag(tag, value).register(registry)).increment();
    }
}
