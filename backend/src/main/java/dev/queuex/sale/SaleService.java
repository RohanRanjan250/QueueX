package dev.queuex.sale;

import dev.queuex.common.ApiException;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sale configuration. The hot path never reads Postgres: sale settings are copied into the
 * sale:{s} Redis hash when the sale is created, and kept in a small in-memory cache here.
 */
@Service
public class SaleService {
    private static final Logger log = LoggerFactory.getLogger(SaleService.class);
    public static final int SHARDS = 10;

    private final SaleRepository repo;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RedisOps redis;
    private final Map<Long, Sale> cache = new ConcurrentHashMap<>();
    static final java.time.Duration DEFAULT_DURATION = java.time.Duration.ofHours(24);
    private volatile List<Sale> active = List.of();

    public SaleService(SaleRepository repo, JdbcTemplate jdbc, TransactionTemplate tx, RedisOps redis) {
        this.repo = repo;
        this.jdbc = jdbc;
        this.tx = tx;
        this.redis = redis;
    }

    public record CreateSale(String name, long pricePaise, int initialStock, Integer holdSeconds,
                             Instant startsAt, Instant endsAt) {}

    public Sale create(CreateSale c) {
        if (c.name() == null || c.name().isBlank()) throw bad("name is required");
        if (c.pricePaise() <= 0) throw bad("pricePaise must be positive");
        if (c.initialStock() <= 0 || c.initialStock() > 1_000_000) throw bad("initialStock must be 1..1000000");
        int hold = c.holdSeconds() == null ? 300 : c.holdSeconds();
        if (hold < 30 || hold > 3600) throw bad("holdSeconds must be 30..3600");
        if (c.startsAt() == null) throw bad("startsAt is required");
        if (c.endsAt() != null && !c.endsAt().isAfter(c.startsAt())) throw bad("endsAt must be after startsAt");
        // Every sale ends. An open-ended one would keep its background jobs running forever.
        Instant endsAt = c.endsAt() != null ? c.endsAt() : c.startsAt().plus(DEFAULT_DURATION);

        long id = tx.execute(s -> {
            long saleId = repo.insert(c.name().trim(), c.pricePaise(), c.initialStock(), hold, c.startsAt(), endsAt);
            jdbc.update("INSERT INTO sale_ledger (sale_id, capacity) VALUES (?, ?)", saleId, c.initialStock());
            jdbc.update("INSERT INTO inventory (sale_id, remaining) VALUES (?, ?)", saleId, c.initialStock());
            for (int i = 0; i < SHARDS; i++) {
                int units = c.initialStock() / SHARDS + (i < c.initialStock() % SHARDS ? 1 : 0);
                jdbc.update("INSERT INTO inventory_shards (sale_id, shard_no, remaining) VALUES (?, ?, ?)", saleId, i, units);
            }
            // Initialise Redis before committing: no other instance can see the sale until its
            // Redis state exists (otherwise their health check would flag it "missing" and pause it).
            // If Redis is down, the whole creation fails instead of leaving a half-made sale.
            initRedis(repo.find(saleId).orElseThrow());
            return saleId;
        });
        Sale sale = repo.find(id).orElseThrow();
        cache.put(id, sale);
        refresh();
        log.info("Created sale {} '{}' stock={} starts={}", id, sale.name(), sale.initialStock(), sale.startsAt());
        return sale;
    }

    /**
     * Writes the sale's config and starting stock into Redis. Stock uses SETNX so this can never
     * reset a live sale. If this step fails, the reserve script reports NOT_READY and recovery
     * rebuilds the state from Postgres.
     */
    public void initRedis(Sale sale) {
        var t = redis.template();
        t.opsForHash().putAll(Keys.sale(sale.id()), saleHash(sale));
        t.opsForValue().setIfAbsent(Keys.stock(sale.id()), Integer.toString(sale.initialStock()));
        redis.ensureGroup(Keys.events(sale.id()), Keys.EVENTS_GROUP);
        redis.ensureGroup(Keys.qevents(sale.id()), Keys.QEVENTS_GROUP);
    }

    public static Map<String, String> saleHash(Sale sale) {
        Map<String, String> h = new HashMap<>();
        h.put("name", sale.name());
        h.put("price_paise", Long.toString(sale.pricePaise()));
        h.put("initial_stock", Integer.toString(sale.initialStock()));
        h.put("hold_ms", Long.toString(sale.holdSeconds() * 1000L));
        h.put("starts_at_ms", Long.toString(sale.startsAt().toEpochMilli()));
        h.put("ends_at_ms", sale.endsAt() == null ? "" : Long.toString(sale.endsAt().toEpochMilli()));
        h.put("per_user_limit", Integer.toString(sale.perUserLimit()));
        h.put("bench_strategy", sale.benchStrategy());
        return h;
    }

    public Sale require(long id) {
        Sale s = cache.get(id);
        if (s != null) return s;
        s = repo.find(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SALE_NOT_FOUND", "No such sale"));
        cache.put(id, s);
        return s;
    }

    public List<Sale> active() { return active; }

    public List<Sale> all() { return repo.all(); }

    public void refresh() {
        List<Sale> list = repo.active();
        for (Sale s : list) cache.put(s.id(), s);
        active = list;
    }

    public void setBenchStrategy(long id, String strategy) {
        repo.setBenchStrategy(id, strategy);
        redis.template().opsForHash().put(Keys.sale(id), "bench_strategy", strategy);
        repo.find(id).ifPresent(s -> cache.put(id, s));
    }

    /** Leader-only: moves SCHEDULED -> LIVE -> SOLD_OUT / ENDED for display and reporting. */
    public void updateStatuses() {
        long now = System.currentTimeMillis();
        for (Sale s : active) {
            String next;
            if (s.ended(now)) next = "ENDED";
            else if (Boolean.TRUE.equals(redis.template().hasKey(Keys.soldout(s.id())))) next = "SOLD_OUT";
            else if (s.started(now)) next = "LIVE";
            else next = "SCHEDULED";
            if (!next.equals(s.status())) repo.updateStatus(s.id(), next);
        }
    }

    private static ApiException bad(String msg) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SALE", msg);
    }
}
