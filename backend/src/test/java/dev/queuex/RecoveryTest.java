package dev.queuex;

import dev.queuex.queue.QueueService;
import dev.queuex.reconcile.Reconciler;
import dev.queuex.redis.Keys;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryTest extends IntegrationTest {
    @Autowired QueueService queue;
    @Autowired Reconciler reconciler;

    private void wipe(long saleId) {
        redis.deleteAll(redis.scan("*" + Keys.tag(saleId) + "*"));
    }

    @Test
    void rebuildsASaleFromPostgresAfterRedisLosesEverything() {
        Sale sale = createSale(10, -1000);
        List<String> rids = new ArrayList<>();
        for (int i = 0; i < 6; i++) rids.add(reserve.reserveRaw(sale.id(), newUser(), "rec-" + i + "-" + sale.id()).reservationId());
        payments.transition(sale.id(), rids.get(0), "PAID", "pay_rec_" + sale.id(), false, "");
        payments.transition(sale.id(), rids.get(1), "EXPIRED", "", false, "");
        List<Long> joiners = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            long u = newUser();
            joiners.add(u);
            queue.join(sale.id(), u, null);
        }
        drain(sale.id());

        wipe(sale.id());
        sales.refresh();
        recovery.checkHealth(sales.active());
        assertThat(redis.template().hasKey(Keys.paused(sale.id()))).isTrue();
        recovery.runPending(sales.active());

        assertThat(redis.template().hasKey(Keys.paused(sale.id()))).isFalse();
        assertThat(stock(sale.id())).isEqualTo(10 - 5);                         // 6 reserved, 1 expired
        assertThat(redis.template().opsForHash().size(Keys.buyers(sale.id()))).isEqualTo(5);
        assertThat(redis.template().opsForZSet().zCard(Keys.holds(sale.id()))).isEqualTo(4);
        assertThat(redis.template().opsForHash().get(Keys.res(sale.id(), rids.get(0)), "status")).isEqualTo("PAID");
        assertThat(Long.parseLong(redis.template().opsForValue().get(Keys.seq(sale.id())))).isGreaterThanOrEqualTo(25);
        // a joiner keeps their place
        QueueService.JoinResponse again = queue.join(sale.id(), joiners.get(3), null);
        assertThat(again.position()).isEqualTo(count("SELECT position FROM queue_entries WHERE sale_id = ? AND user_id = ?",
                sale.id(), joiners.get(3)));

        drain(sale.id());
        Reconciler.Report report = reconciler.run(sale.id());
        assertThat(report.checks().stream().filter(c -> c.invariant().equals("I1")).allMatch(Reconciler.Check::ok))
                .as(report.checks().toString()).isTrue();
    }

    @Test
    void neverOversellsEvenWhenAStaleRedisSoldUnitsItForgot() {
        Sale sale = createSale(5, -1000);
        for (int i = 0; i < 5; i++) reserve.reserveRaw(sale.id(), newUser(), "stale-" + i + "-" + sale.id());
        drain(sale.id());

        // Redis comes back empty and is (wrongly) re-initialised with full stock, then sells 2 more
        wipe(sale.id());
        sales.initRedis(sale);
        for (int i = 0; i < 2; i++) reserve.reserveRaw(sale.id(), newUser(), "ghost-" + i + "-" + sale.id());

        recovery.flag(sale.id());
        recovery.runPending(List.of(sale));
        assertThat(stock(sale.id())).isZero();
        assertThat(redis.template().opsForHash().size(Keys.buyers(sale.id()))).isEqualTo(5);

        drain(sale.id());
        recovery.runPending(List.of(sale)); // the writer's backstop may ask for one more pass
        assertThat(count("SELECT live FROM sale_ledger WHERE sale_id = ?", sale.id())).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ? AND status IN ('HELD', 'PAID')", sale.id())).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ? AND status = 'VOID'", sale.id())).isEqualTo(2);
        Reconciler.Report report = reconciler.run(sale.id());
        assertThat(report.violations()).as(report.checks().toString()).isZero();
    }
}
