package dev.queuex.support;

import dev.queuex.payment.PaymentService;
import dev.queuex.queue.AdmissionService;
import dev.queuex.recovery.RecoveryService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.RedisOps;
import dev.queuex.reserve.ReserveService;
import dev.queuex.sale.Sale;
import dev.queuex.sale.SaleService;
import dev.queuex.stream.OrderWriter;
import dev.queuex.stream.QueueEventWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real Postgres and Redis (no mocks, no H2): concurrency bugs only show up on the real engines.
 * Containers start once and are shared by every test class. Background jobs are off so each
 * test drives the workers explicitly and deterministically.
 */
@SpringBootTest
public abstract class IntegrationTest {
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=300");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    protected static final FakeGateway GATEWAY;
    private static final AtomicLong USERS = new AtomicLong(1_000_000);

    static {
        POSTGRES.start();
        REDIS.start();
        try {
            GATEWAY = new FakeGateway();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "60");
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("queuex.gateway-url", GATEWAY::url);
        r.add("queuex.workers-enabled", () -> "false");
        r.add("queuex.test-auth-enabled", () -> "true");
        r.add("queuex.chaos-enabled", () -> "true");
        r.add("queuex.limits.per-user-per-second", () -> "1000");
        r.add("queuex.bench.naive-race-window-micros", () -> "2000");
    }

    @Autowired protected SaleService sales;
    @Autowired protected RedisOps redis;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ReserveService reserve;
    @Autowired protected PaymentService payments;
    @Autowired protected OrderWriter orderWriter;
    @Autowired protected QueueEventWriter queueWriter;
    @Autowired protected RecoveryService recovery;
    @Autowired protected AdmissionService admission;

    protected Sale createSale(int stock, long startsInMs) {
        return sales.create(new SaleService.CreateSale("Air QueueX 1", 999_900, stock, 300,
                Instant.now().plusMillis(startsInMs), null));
    }

    protected static long newUser() { return USERS.incrementAndGet(); }

    protected void drain(long saleId) {
        while (orderWriter.drain(saleId, 50) > 0) { }
        while (queueWriter.drain(saleId, 50) > 0) { }
    }

    protected long stock(long saleId) {
        return Long.parseLong(redis.template().opsForValue().get(Keys.stock(saleId)));
    }

    protected long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
