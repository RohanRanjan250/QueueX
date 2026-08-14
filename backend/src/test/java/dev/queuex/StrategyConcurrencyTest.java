package dev.queuex;

import dev.queuex.bench.BenchService;
import dev.queuex.bench.InventoryStrategy;
import dev.queuex.bench.StrategyName;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 400 threads, 100 units, all released at once by a CountDownLatch start line. */
class StrategyConcurrencyTest extends IntegrationTest {
    private static final int UNITS = 100, BUYERS = 400;

    @Autowired BenchService bench;

    @ParameterizedTest
    @EnumSource(value = StrategyName.class, names = {"PESSIMISTIC", "CONDITIONAL", "OPTIMISTIC", "SHARDED", "REDIS_LUA"})
    void neverOversells(StrategyName name) throws Exception {
        Sale sale = createSale(UNITS, -1000);
        int won = race(bench.strategy(name), sale.id());
        assertThat(won).as(name + " sold").isEqualTo(UNITS);
        if (name != StrategyName.REDIS_LUA) {
            assertThat(count("SELECT count(*) FROM bench_claims WHERE sale_id = ?", sale.id())).isEqualTo(UNITS);
        } else {
            assertThat(stock(sale.id())).isZero();
        }
    }

    @Test
    void naiveReadThenWriteOversells() throws Exception {
        Sale sale = createSale(UNITS, -1000);
        int won = race(bench.strategy(StrategyName.NAIVE), sale.id());
        assertThat(won).as("the bug this project exists to demonstrate").isGreaterThan(UNITS);
        assertThat(count("SELECT count(*) FROM bench_claims WHERE sale_id = ?", sale.id())).isEqualTo(won);
    }

    private int race(InventoryStrategy s, long saleId) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(BUYERS);
        CountDownLatch ready = new CountDownLatch(BUYERS), go = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < BUYERS; i++) {
            long user = newUser();
            fs.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                if (s.reserve(saleId, user).ok()) won.incrementAndGet();
                return null;
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdown();
        return won.get();
    }
}
