package dev.queuex.metrics;

import dev.queuex.reconcile.Reconciler;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToDoubleFunction;

/** Live numbers for the admin dashboard, and the per-sale Prometheus gauges. */
@Service
public class StatsService {
    private final RedisOps redis;
    private final SaleService sales;
    private final Reconciler reconciler;
    private final MeterRegistry registry;
    private final Map<Long, Map<String, Long>> snapshot = new ConcurrentHashMap<>();
    private final Set<Long> registered = ConcurrentHashMap.newKeySet();

    public StatsService(RedisOps redis, SaleService sales, Reconciler reconciler, QueueXMetrics metrics) {
        this.redis = redis;
        this.sales = sales;
        this.reconciler = reconciler;
        this.registry = metrics.registry();
    }

    public Map<String, Long> stats(long saleId) {
        var t = redis.template();
        Map<String, Long> m = new LinkedHashMap<>();
        Sale sale = sales.require(saleId);
        m.put("initialStock", (long) sale.initialStock());
        m.put("stock", num(t.opsForValue().get(Keys.stock(saleId))));
        m.put("holds", size(t.opsForZSet().zCard(Keys.holds(saleId))));
        m.put("live", size(t.opsForHash().size(Keys.buyers(saleId))));
        Map<Object, Object> st = t.opsForHash().entries(Keys.stats(saleId));
        for (String k : new String[]{"paid", "join", "reserve_ok", "reserve_soldout", "reserve_dup", "expired", "voided", "serving_hits"}) {
            m.put(k, num(st.get(k)));
        }
        long seq = num(t.opsForValue().get(Keys.seq(saleId)));
        long serving = num(t.opsForValue().get(Keys.serving(saleId)));
        m.put("joined", seq);
        m.put("serving", serving);
        m.put("queueLength", Math.max(0, seq - serving));
        m.put("admitRate", num(t.opsForValue().get(Keys.rate(saleId))));
        m.put("outstandingTokens", size(t.opsForZSet().zCard(Keys.admitted(saleId))));
        m.put("soldOut", Boolean.TRUE.equals(t.hasKey(Keys.soldout(saleId))) ? 1L : 0L);
        m.put("paused", Boolean.TRUE.equals(t.hasKey(Keys.paused(saleId))) ? 1L : 0L);
        m.put("orderStreamLag", redis.streamBacklog(Keys.events(saleId), Keys.EVENTS_GROUP));
        m.put("queueStreamLag", redis.streamBacklog(Keys.qevents(saleId), Keys.QEVENTS_GROUP));
        m.put("violations", (long) reconciler.lastViolations(saleId));
        m.put("serverTimeMs", redis.nowMs());
        return m;
    }

    /** Refreshes the gauge snapshot; runs every second on every instance. */
    public void poll() {
        for (Sale s : sales.active()) {
            snapshot.put(s.id(), stats(s.id()));
            if (registered.add(s.id())) register(s.id());
        }
    }

    private void register(long saleId) {
        gauge("queuex.stock.remaining", saleId, m -> m.get("stock"));
        gauge("queuex.holds.active", saleId, m -> m.get("holds"));
        gauge("queuex.paid", saleId, m -> m.get("paid"));
        gauge("queuex.queue.length", saleId, m -> m.get("queueLength"));
        gauge("queuex.queue.serving", saleId, m -> m.get("serving"));
        gauge("queuex.admit.rate", saleId, m -> m.get("admitRate"));
        gauge("queuex.stream.lag.orders", saleId, m -> m.get("orderStreamLag"));
        gauge("queuex.stream.lag.queue", saleId, m -> m.get("queueStreamLag"));
        gauge("queuex.invariant.violations", saleId, m -> m.get("violations"));
        gauge("queuex.paused", saleId, m -> m.get("paused"));
    }

    private void gauge(String name, long saleId, ToDoubleFunction<Map<String, Long>> f) {
        Gauge.builder(name, () -> {
            Map<String, Long> m = snapshot.get(saleId);
            return m == null ? 0 : f.applyAsDouble(m);
        }).tag("sale", Long.toString(saleId)).register(registry);
    }

    private static long num(Object o) {
        if (o == null) return 0;
        try { return Long.parseLong(o.toString()); } catch (NumberFormatException e) { return 0; }
    }

    private static long size(Long l) { return l == null ? 0 : l; }
}
