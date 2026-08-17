package dev.queuex;

import dev.queuex.queue.QueueService;
import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class AdmissionTest extends IntegrationTest {
    @Autowired QueueService queue;

    private void join(Sale sale, int n) {
        for (int i = 0; i < n; i++) queue.join(sale.id(), newUser(), null);
    }

    private void nextSecond() throws InterruptedException {
        long now = redis.nowMs();
        Thread.sleep(1000 - now % 1000 + 20);
    }

    @Test
    void admitsAtTheConfiguredRateAndOnlyOncePerSecondClusterWide() throws Exception {
        Sale sale = createSale(500, -1000);
        join(sale, 1000);
        nextSecond();
        LuaResult first = admission.tick(sale);
        LuaResult second = admission.tick(sale); // another instance, same second
        assertThat(first.code()).isEqualTo(1);
        assertThat(first.asLong(1)).isEqualTo(200);
        assertThat(second.code()).isZero();
        assertThat(queue.serving(sale.id()).serving()).isEqualTo(200);
    }

    @Test
    void doesNotRunAheadOfPeopleWhoHaveNotClaimedTheirTurn() throws Exception {
        Sale sale = createSale(10, -1000);
        join(sale, 100);
        nextSecond();
        assertThat(admission.tick(sale).asLong(1)).isEqualTo(15); // 10 units x 1.5 over-admit
        nextSecond();
        assertThat(admission.tick(sale).asLong(1)).isZero();      // those 15 have not claimed yet
    }

    @Test
    void positionsAreUniqueAndJoiningTwiceKeepsYourPlace() {
        Sale sale = createSale(10, -1000);
        long u = newUser();
        long p1 = queue.join(sale.id(), u, null).position();
        long p2 = queue.join(sale.id(), newUser(), null).position();
        assertThat(queue.join(sale.id(), u, null).position()).isEqualTo(p1);
        assertThat(p2).isEqualTo(p1 + 1);
    }

    @Test
    void soldOutFlipsOnceNoStockAndNoHoldsRemain() throws Exception {
        Sale sale = createSale(1, -1000);
        String rid = reserve.reserveRaw(sale.id(), newUser(), "only-one-" + sale.id()).reservationId();
        nextSecond();
        admission.tick(sale);
        assertThat(queue.serving(sale.id()).soldOut()).as("a hold may still expire").isFalse();
        payments.transition(sale.id(), rid, "PAID", "pay_so_" + sale.id(), false, "");
        nextSecond();
        assertThat(admission.tick(sale).code()).isEqualTo(2);
        assertThat(queue.serving(sale.id()).soldOut()).isTrue();
        assertThat(redis.template().opsForHash().get(Keys.sale(sale.id()), "soldout_at_ms")).isNotNull();
    }
}
