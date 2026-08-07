package dev.queuex.bench;

import dev.queuex.config.QueueXProperties;
import dev.queuex.reserve.ReserveService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;

/** The six strategies from the design, side by side. SQL strategies record a bench_claims row per win. */
@Component
public class SqlStrategies {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ReserveService reserve;
    private final int naiveRaceMicros;

    public SqlStrategies(JdbcTemplate jdbc, TransactionTemplate tx, ReserveService reserve, QueueXProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.reserve = reserve;
        this.naiveRaceMicros = props.bench().naiveRaceWindowMicros();
    }

    public List<InventoryStrategy> all() {
        return List.of(naive(), pessimistic(), conditional(), optimistic(), redisLua(), sharded());
    }

    private void claim(long saleId, long userId, StrategyName s) {
        jdbc.update("INSERT INTO bench_claims (sale_id, user_id, strategy) VALUES (?, ?, ?)", saleId, userId, s.name());
    }

    /** A: two buyers both read remaining = 1, both write 0, both "win". */
    InventoryStrategy naive() {
        return new Named(StrategyName.NAIVE, (saleId, userId) -> {
            Integer remaining = jdbc.queryForObject("SELECT remaining FROM inventory WHERE sale_id = ?", Integer.class, saleId);
            if (remaining == null || remaining <= 0) return InventoryStrategy.Result.soldOut(0);
            if (naiveRaceMicros > 0) LockSupport.parkNanos(naiveRaceMicros * 1000L);
            jdbc.update("UPDATE inventory SET remaining = ? WHERE sale_id = ?", remaining - 1, saleId);
            claim(saleId, userId, StrategyName.NAIVE);
            return InventoryStrategy.Result.ok(0);
        });
    }

    /** B: correct, but every buyer queues on the same row lock. */
    InventoryStrategy pessimistic() {
        return new Named(StrategyName.PESSIMISTIC, (saleId, userId) -> tx.execute(s -> {
            Integer remaining = jdbc.queryForObject(
                    "SELECT remaining FROM inventory WHERE sale_id = ? FOR UPDATE", Integer.class, saleId);
            if (remaining == null || remaining <= 0) return InventoryStrategy.Result.soldOut(0);
            jdbc.update("UPDATE inventory SET remaining = remaining - 1 WHERE sale_id = ?", saleId);
            claim(saleId, userId, StrategyName.PESSIMISTIC);
            return InventoryStrategy.Result.ok(0);
        }));
    }

    /** C: check and decrement in one statement. The best pure-SQL answer. */
    InventoryStrategy conditional() {
        return new Named(StrategyName.CONDITIONAL, (saleId, userId) -> tx.execute(s -> {
            List<Integer> rows = jdbc.queryForList("""
                    UPDATE inventory SET remaining = remaining - 1
                    WHERE sale_id = ? AND remaining > 0 RETURNING remaining""", Integer.class, saleId);
            if (rows.isEmpty()) return InventoryStrategy.Result.soldOut(0);
            claim(saleId, userId, StrategyName.CONDITIONAL);
            return InventoryStrategy.Result.ok(0);
        }));
    }

    /** D: correct, but under contention most attempts lose and retry. */
    InventoryStrategy optimistic() {
        return new Named(StrategyName.OPTIMISTIC, (saleId, userId) -> {
            for (int attempt = 0; attempt < 200; attempt++) {
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT remaining, version FROM inventory WHERE sale_id = ?", saleId);
                int remaining = ((Number) row.get("remaining")).intValue();
                long version = ((Number) row.get("version")).longValue();
                if (remaining <= 0) return InventoryStrategy.Result.soldOut(attempt);
                final int retries = attempt;
                Boolean won = tx.execute(s -> {
                    int n = jdbc.update("""
                            UPDATE inventory SET remaining = remaining - 1, version = version + 1
                            WHERE sale_id = ? AND version = ? AND remaining > 0""", saleId, version);
                    if (n == 1) claim(saleId, userId, StrategyName.OPTIMISTIC);
                    return n == 1;
                });
                if (Boolean.TRUE.equals(won)) return InventoryStrategy.Result.ok(retries);
                Thread.onSpinWait();
            }
            return InventoryStrategy.Result.soldOut(200); // gave up: counts as a failed attempt
        });
    }

    /** E: the production script. */
    InventoryStrategy redisLua() {
        return new Named(StrategyName.REDIS_LUA, (saleId, userId) -> {
            ReserveService.Raw r = reserve.reserveRaw(saleId, userId, "bench-" + UUID.randomUUID());
            boolean ok = r.outcome() == ReserveService.Outcome.OK;
            return ok ? InventoryStrategy.Result.ok(0) : InventoryStrategy.Result.soldOut(0);
        });
    }

    /** F: start at a random shard, move on when it is empty. */
    InventoryStrategy sharded() {
        return new Named(StrategyName.SHARDED, (saleId, userId) -> {
            Integer shards = jdbc.queryForObject("SELECT count(*) FROM inventory_shards WHERE sale_id = ?", Integer.class, saleId);
            int n = shards == null ? 0 : shards;
            int start = n == 0 ? 0 : ThreadLocalRandom.current().nextInt(n);
            for (int i = 0; i < n; i++) {
                int shard = (start + i) % n;
                Boolean won = tx.execute(s -> {
                    List<Integer> rows = jdbc.queryForList("""
                            UPDATE inventory_shards SET remaining = remaining - 1
                            WHERE sale_id = ? AND shard_no = ? AND remaining > 0 RETURNING remaining""",
                            Integer.class, saleId, shard);
                    if (rows.isEmpty()) return false;
                    claim(saleId, userId, StrategyName.SHARDED);
                    return true;
                });
                if (Boolean.TRUE.equals(won)) return InventoryStrategy.Result.ok(i);
            }
            return InventoryStrategy.Result.soldOut(n);
        });
    }

    @FunctionalInterface
    interface Impl {
        InventoryStrategy.Result reserve(long saleId, long userId);
    }

    record Named(StrategyName name, Impl impl) implements InventoryStrategy {
        @Override
        public Result reserve(long saleId, long userId) { return impl.reserve(saleId, userId); }
    }
}
