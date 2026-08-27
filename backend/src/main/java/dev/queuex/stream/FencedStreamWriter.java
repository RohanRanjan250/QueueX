package dev.queuex.stream;

import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Copies a Redis Stream into Postgres, in order, exactly once in effect.
 *
 *  - One logical writer per stream. All instances use the same consumer name, so whoever is the
 *    writer first re-reads the previous writer's unacknowledged entries (in order), then new ones.
 *  - Fencing: becoming the writer bumps a token in Postgres; every batch transaction checks it.
 *    A paused old writer that wakes up finds a newer token, rolls back and steps down.
 *  - XACK happens only after the commit (at-least-once delivery); writes are idempotent.
 *  - A batch that keeps failing is retried entry by entry; an entry that still fails is parked in
 *    stream_dead_letters so it cannot block the stream.
 */
public abstract class FencedStreamWriter {
    private static final Logger log = LoggerFactory.getLogger(FencedStreamWriter.class);
    private static final int MAX_ENTRY_FAILURES = 5;

    protected final RedisOps redis;
    protected final JdbcTemplate jdbc;
    protected final TransactionTemplate tx;
    protected final QueueXMetrics metrics;
    private final Map<Long, Long> tokens = new ConcurrentHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    private final Map<Long, ReentrantLock> locks = new ConcurrentHashMap<>();

    protected FencedStreamWriter(RedisOps redis, JdbcTemplate jdbc, TransactionTemplate tx, QueueXMetrics metrics) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.tx = tx;
        this.metrics = metrics;
    }

    protected abstract String stream(long saleId);

    protected abstract String group();

    protected abstract int batchSize();

    /** Applies a batch inside the open transaction. Must be idempotent. */
    protected abstract void apply(long saleId, List<MapRecord<String, Object, Object>> batch, List<Runnable> afterCommit);

    public static class StaleFenceException extends RuntimeException {
        StaleFenceException(String stream) { super("stale fence for " + stream); }
    }

    /** Drains up to maxBatches batches. Returns the number of entries written. */
    public int drain(long saleId, int maxBatches) {
        ReentrantLock lock = locks.computeIfAbsent(saleId, id -> new ReentrantLock());
        if (!lock.tryLock()) return 0;   // one drain per stream at a time, so order is kept
        try {
            return drainLocked(saleId, maxBatches);
        } finally {
            lock.unlock();
        }
    }

    private int drainLocked(long saleId, int maxBatches) {
        String stream = stream(saleId);
        long token = tokens.computeIfAbsent(saleId, id -> acquireFence(stream));
        int total = 0;
        for (int i = 0; i < maxBatches; i++) {
            List<MapRecord<String, Object, Object>> batch = read(stream, ReadOffset.from("0"));
            if (batch.isEmpty()) batch = read(stream, ReadOffset.lastConsumed());
            if (batch.isEmpty()) break;
            try {
                commit(saleId, stream, token, batch);
                batch.forEach(r -> failures.remove(r.getId().getValue()));
            } catch (StaleFenceException e) {
                log.warn("Another writer took over {}; stepping down", stream);
                tokens.remove(saleId);
                return total;
            } catch (RuntimeException e) {
                log.warn("Batch on {} failed ({}), retrying entry by entry", stream, e.toString());
                if (!oneByOne(saleId, stream, token, batch)) return total;
            }
            total += batch.size();
        }
        return total;
    }

    public void stepDown() { tokens.clear(); }

    private boolean oneByOne(long saleId, String stream, long token, List<MapRecord<String, Object, Object>> batch) {
        for (MapRecord<String, Object, Object> r : batch) {
            String id = r.getId().getValue();
            try {
                commit(saleId, stream, token, List.of(r));
                failures.remove(id);
            } catch (StaleFenceException e) {
                tokens.remove(saleId);
                return false;
            } catch (RuntimeException e) {
                int n = failures.merge(id, 1, Integer::sum);
                if (n < MAX_ENTRY_FAILURES) {
                    log.warn("Entry {} on {} failed {} times: {}", id, stream, n, e.toString());
                    return false; // keep order: stop here, retry on the next drain
                }
                log.error("Parking entry {} on {} after {} failures: {}", id, stream, n, e.toString());
                jdbc.update("INSERT INTO stream_dead_letters (stream, entry_id, payload, error) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING", stream, id, String.valueOf(r.getValue()), e.toString());
                redis.template().opsForStream().acknowledge(stream, group(), r.getId());
                failures.remove(id);
                metrics.deadLetter(stream);
            }
        }
        return true;
    }

    private void commit(long saleId, String stream, long token, List<MapRecord<String, Object, Object>> batch) {
        List<Runnable> afterCommit = new ArrayList<>();
        tx.executeWithoutResult(s -> {
            Integer ok = jdbc.update("UPDATE writer_fence SET token = token WHERE stream = ? AND token = ?", stream, token);
            if (ok == 0) throw new StaleFenceException(stream);
            apply(saleId, batch, afterCommit);
        });
        RecordId[] ids = batch.stream().map(MapRecord::getId).toArray(RecordId[]::new);
        redis.template().opsForStream().acknowledge(stream, group(), ids);
        for (Runnable r : afterCommit) {
            try {
                r.run();
            } catch (RuntimeException e) {
                log.warn("After-commit action on {} failed (reconciler will catch it): {}", stream, e.toString());
            }
        }
    }

    private long acquireFence(String stream) {
        Long t = jdbc.queryForObject("""
                INSERT INTO writer_fence (stream, token) VALUES (?, 1)
                ON CONFLICT (stream) DO UPDATE SET token = writer_fence.token + 1
                RETURNING token""", Long.class, stream);
        log.info("Writer for {} acquired fence token {}", stream, t);
        return t;
    }

    @SuppressWarnings("unchecked")
    private List<MapRecord<String, Object, Object>> read(String stream, ReadOffset offset) {
        var ops = redis.template().opsForStream();
        StreamReadOptions opts = StreamReadOptions.empty().count(batchSize());
        Consumer consumer = Consumer.from(group(), Keys.WRITER_CONSUMER);
        try {
            List<MapRecord<String, Object, Object>> l = ops.read(consumer, opts, StreamOffset.create(stream, offset));
            return l == null ? List.of() : l;
        } catch (RuntimeException e) {
            if (String.valueOf(e.getMessage()).contains("NOGROUP") || String.valueOf(e.getCause()).contains("NOGROUP")) {
                redis.ensureGroup(stream, group());
                return List.of();
            }
            throw e;
        }
    }

    protected static String field(MapRecord<String, Object, Object> r, String name) {
        Object v = r.getValue().get(name);
        return v == null ? null : v.toString();
    }
}
