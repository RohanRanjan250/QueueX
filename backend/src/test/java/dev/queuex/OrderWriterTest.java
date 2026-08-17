package dev.queuex;

import dev.queuex.redis.Keys;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OrderWriterTest extends IntegrationTest {

    @Test
    void replayingTheWholeStreamChangesNothing() {
        Sale sale = createSale(20, -1000);
        for (int i = 0; i < 10; i++) reserve.reserveRaw(sale.id(), newUser(), "replay-" + i + "-" + sale.id());
        drain(sale.id());
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ?", sale.id())).isEqualTo(10);

        // at-least-once delivery: feed every event in again
        var stream = redis.template().opsForStream();
        List<MapRecord<String, Object, Object>> all = stream.range(Keys.events(sale.id()), Range.unbounded());
        for (MapRecord<String, Object, Object> r : all) stream.add(Keys.events(sale.id()), new HashMap<>(r.getValue()));
        drain(sale.id());

        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ?", sale.id())).isEqualTo(10);
        assertThat(count("SELECT live FROM sale_ledger WHERE sale_id = ?", sale.id())).isEqualTo(10);
    }

    @Test
    void postgresRefusesToBackMoreLiveOrdersThanStock() {
        Sale sale = createSale(3, -1000);
        for (int i = 0; i < 3; i++) reserve.reserveRaw(sale.id(), newUser(), "cap-" + i + "-" + sale.id());
        drain(sale.id());

        // Simulate a Redis that wrongly sold a 4th unit (only possible after a crash).
        String rid = UUID.randomUUID().toString();
        long user = newUser();
        redis.template().opsForHash().putAll(Keys.res(sale.id(), rid), Map.of("user", Long.toString(user),
                "status", "HOLD", "expires_at", "9999999999999", "created_at", "1", "amount", "999900"));
        redis.template().opsForStream().add(Keys.events(sale.id()), Map.of("type", "RESERVED", "rid", rid,
                "user", Long.toString(user), "amount", "999900", "expires_at", "9999999999999", "at", "1"));
        drain(sale.id());

        assertThat(count("SELECT live FROM sale_ledger WHERE sale_id = ?", sale.id())).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT status || ':' || void_reason FROM orders WHERE reservation_id = ?::uuid",
                String.class, rid)).isEqualTo("VOID:CAPACITY");
        assertThat(redis.template().opsForHash().get(Keys.res(sale.id(), rid), "status")).isEqualTo("VOID");
        assertThat(redis.template().hasKey(Keys.recover(sale.id()))).isTrue();
    }

    @Test
    void aStaleWriterIsFencedOutAndLosesNothing() {
        Sale sale = createSale(10, -1000);
        reserve.reserveRaw(sale.id(), newUser(), "fence-1-" + sale.id());
        drain(sale.id()); // this instance now holds a fence token

        // another instance becomes the writer
        jdbc.update("UPDATE writer_fence SET token = token + 1 WHERE stream = ?", Keys.events(sale.id()));
        reserve.reserveRaw(sale.id(), newUser(), "fence-2-" + sale.id());
        assertThat(orderWriter.drain(sale.id(), 10)).isZero();
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ?", sale.id())).isEqualTo(1);

        // stepping down then retaking leadership re-reads the pending entry
        drain(sale.id());
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ?", sale.id())).isEqualTo(2);
    }
}
