package dev.queuex.stream;

import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Persists queue joins and admissions: the fairness audit trail and the recovery source for the queue. */
@Component
public class QueueEventWriter extends FencedStreamWriter {

    public QueueEventWriter(RedisOps redis, JdbcTemplate jdbc, TransactionTemplate tx, QueueXMetrics metrics) {
        super(redis, jdbc, tx, metrics);
    }

    @Override protected String stream(long saleId) { return Keys.qevents(saleId); }
    @Override protected String group() { return Keys.QEVENTS_GROUP; }
    @Override protected int batchSize() { return 1000; }

    @Override
    protected void apply(long saleId, List<MapRecord<String, Object, Object>> batch, List<Runnable> afterCommit) {
        List<Object[]> joins = new ArrayList<>();
        List<Object[]> admits = new ArrayList<>();
        for (MapRecord<String, Object, Object> r : batch) {
            String type = field(r, "type");
            Timestamp at = Timestamp.from(Instant.ofEpochMilli(Long.parseLong(field(r, "at"))));
            long user = Long.parseLong(field(r, "user"));
            long pos = Long.parseLong(field(r, "pos"));
            if ("JOINED".equals(type)) {
                joins.add(new Object[]{saleId, user, pos, at});
            } else if ("ADMITTED".equals(type)) {
                admits.add(new Object[]{r.getId().getValue(), saleId, user, pos, Long.parseLong(field(r, "serving")), at});
            }
        }
        if (!joins.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO queue_entries (sale_id, user_id, position, joined_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT DO NOTHING", joins);
        }
        if (!admits.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO admissions (stream_id, sale_id, user_id, position, serving_at_admit, admitted_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", admits);
        }
    }
}
