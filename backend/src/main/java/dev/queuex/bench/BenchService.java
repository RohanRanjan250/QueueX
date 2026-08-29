package dev.queuex.bench;

import dev.queuex.common.ApiException;
import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Benchmark mode: the same request goes through whichever strategy the sale is switched to.
 * Successes are counted in Redis so the oversell count is exact across instances.
 */
@Service
public class BenchService {
    private final Map<StrategyName, InventoryStrategy> strategies = new EnumMap<>(StrategyName.class);
    private final SaleService sales;
    private final RedisOps redis;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final QueueXMetrics metrics;

    public BenchService(SqlStrategies all, SaleService sales, RedisOps redis, JdbcTemplate jdbc,
                        TransactionTemplate tx, QueueXMetrics metrics) {
        all.all().forEach(s -> strategies.put(s.name(), s));
        this.sales = sales;
        this.redis = redis;
        this.jdbc = jdbc;
        this.tx = tx;
        this.metrics = metrics;
    }

    public InventoryStrategy strategy(StrategyName name) { return strategies.get(name); }

    public Map<String, Object> reserve(long saleId, long userId) {
        StrategyName name = strategyOf(saleId);
        Timer.Sample sample = Timer.start();
        InventoryStrategy.Result r;
        try {
            r = strategies.get(name).reserve(saleId, userId);
        } finally {
            sample.stop(metrics.reserveLatency(name.name()));
        }
        var ops = redis.template().opsForValue();
        if (r.ok()) ops.increment(Keys.benchOk(saleId));
        if (r.retries() > 0) ops.increment(Keys.benchRetries(saleId), r.retries());
        if (!r.ok()) throw new ApiException(HttpStatus.GONE, "SOLD_OUT", "Sold out");
        return Map.of("ok", true, "strategy", name.name(), "retries", r.retries());
    }

    public void switchTo(long saleId, StrategyName name) {
        sales.require(saleId);
        sales.setBenchStrategy(saleId, name.name());
    }

    /**
     * The strategy lives in the Redis sale hash, so every instance switches at once. Reading it from
     * each instance's sale cache let a stale instance serve with the old strategy for up to 2 s.
     */
    StrategyName strategyOf(long saleId) {
        Object v = redis.template().opsForHash().get(Keys.sale(saleId), "bench_strategy");
        return StrategyName.valueOf(v != null ? v.toString() : sales.require(saleId).benchStrategy());
    }

    /** Puts a benchmark sale back to full stock in Postgres and Redis. Never use on a real sale. */
    public void reset(long saleId) {
        Sale sale = sales.require(saleId);
        var t = redis.template();
        t.opsForValue().set(Keys.paused(saleId), "1");
        try {
            tx.executeWithoutResult(s -> {
                jdbc.update("UPDATE inventory SET remaining = ?, version = 0 WHERE sale_id = ?", sale.initialStock(), saleId);
                for (int i = 0; i < SaleService.SHARDS; i++) {
                    int units = sale.initialStock() / SaleService.SHARDS + (i < sale.initialStock() % SaleService.SHARDS ? 1 : 0);
                    jdbc.update("UPDATE inventory_shards SET remaining = ? WHERE sale_id = ? AND shard_no = ?", units, saleId, i);
                }
                jdbc.update("DELETE FROM bench_claims WHERE sale_id = ?", saleId);
                jdbc.update("DELETE FROM orders WHERE sale_id = ?", saleId);
                jdbc.update("UPDATE sale_ledger SET live = 0 WHERE sale_id = ?", saleId);
            });
            List<String> keys = new ArrayList<>(redis.scan(Keys.resPattern(saleId)));
            keys.addAll(redis.scan("idem:" + Keys.tag(saleId) + ":*"));
            keys.addAll(List.of(Keys.buyers(saleId), Keys.holds(saleId), Keys.benchOk(saleId),
                    Keys.benchRetries(saleId), Keys.soldout(saleId), Keys.stats(saleId), Keys.events(saleId)));
            redis.deleteAll(keys);
            t.opsForValue().set(Keys.stock(saleId), Integer.toString(sale.initialStock()));
            redis.ensureGroup(Keys.events(saleId), Keys.EVENTS_GROUP);
        } finally {
            t.delete(Keys.paused(saleId));
        }
    }

    public Map<String, Object> report(long saleId) {
        Sale sale = sales.require(saleId);
        var ops = redis.template().opsForValue();
        long ok = parse(ops.get(Keys.benchOk(saleId)));
        long retries = parse(ops.get(Keys.benchRetries(saleId)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saleId", saleId);
        StrategyName strategy = strategyOf(saleId);
        out.put("strategy", strategy.name());
        out.put("initialStock", sale.initialStock());
        out.put("successes", ok);
        out.put("retries", retries);
        // Units sold come from the store itself, not from the success counter.
        long sold;
        if (strategy == StrategyName.REDIS_LUA) {
            long left = parse(ops.get(Keys.stock(saleId)));
            out.put("redisStockLeft", left);
            sold = sale.initialStock() - left;
        } else {
            sold = jdbc.queryForObject("SELECT count(*) FROM bench_claims WHERE sale_id = ?", Long.class, saleId);
            out.put("dbClaims", sold);
        }
        out.put("sold", sold);
        out.put("oversold", Math.max(0, sold - sale.initialStock()));
        return out;
    }

    private static long parse(String s) { return s == null ? 0 : Long.parseLong(s); }
}
