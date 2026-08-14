package dev.queuex;

import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.reserve.ReserveService.Outcome;
import dev.queuex.reserve.ReserveService.Raw;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ReservationScriptsTest extends IntegrationTest {

    @Test
    void sellsExactlyTheStockWhen2000BuyersRaceFor500() throws Exception {
        Sale sale = createSale(500, -1000);
        int buyers = 2000;
        ExecutorService pool = Executors.newFixedThreadPool(200);
        CountDownLatch ready = new CountDownLatch(buyers), go = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger(), soldOut = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            long user = newUser();
            fs.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                Raw r = reserve.reserveRaw(sale.id(), user, "key-" + user);
                if (r.outcome() == Outcome.OK) ok.incrementAndGet();
                if (r.outcome() == Outcome.SOLD_OUT) soldOut.incrementAndGet();
                return null;
            }));
        }
        go.countDown(); // the start line: everyone goes at once
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(500);
        assertThat(soldOut.get()).isEqualTo(1500);
        assertThat(stock(sale.id())).isZero();
        assertThat(redis.template().opsForHash().size(Keys.buyers(sale.id()))).isEqualTo(500);

        drain(sale.id());
        assertThat(count("SELECT count(*) FROM orders WHERE sale_id = ? AND status = 'HELD'", sale.id())).isEqualTo(500);
        assertThat(count("SELECT live FROM sale_ledger WHERE sale_id = ?", sale.id())).isEqualTo(500);
    }

    @Test
    void retriesWithTheSameKeyReturnTheSameReservation() {
        Sale sale = createSale(10, -1000);
        long user = newUser();
        Raw first = reserve.reserveRaw(sale.id(), user, "same-key-1");
        Raw again = reserve.reserveRaw(sale.id(), user, "same-key-1");
        Raw otherKey = reserve.reserveRaw(sale.id(), user, "another-key");

        assertThat(first.outcome()).isEqualTo(Outcome.OK);
        assertThat(again.outcome()).isEqualTo(Outcome.REPLAY);
        assertThat(again.reservationId()).isEqualTo(first.reservationId());
        assertThat(otherKey.outcome()).isEqualTo(Outcome.ALREADY_HAVE_ONE);
        assertThat(otherKey.reservationId()).isEqualTo(first.reservationId());
        assertThat(stock(sale.id())).isEqualTo(9);
    }

    @Test
    void missingStockMeansNotReadyNotSoldOut() {
        Sale sale = createSale(10, -1000);
        redis.template().delete(Keys.stock(sale.id()));
        assertThat(reserve.reserveRaw(sale.id(), newUser(), "k-missing-1").outcome()).isEqualTo(Outcome.NOT_READY);
    }

    @Test
    void pausedSaleRefusesReservations() {
        Sale sale = createSale(10, -1000);
        redis.template().opsForValue().set(Keys.paused(sale.id()), "1");
        assertThat(reserve.reserveRaw(sale.id(), newUser(), "k-paused-1").outcome()).isEqualTo(Outcome.PAUSED);
        assertThat(stock(sale.id())).isEqualTo(10);
    }

    @Test
    void paymentAndExpiryRacingHaveExactlyOneWinner() throws Exception {
        Sale sale = createSale(100, -1000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int paidWins = 0, expiryWins = 0;
        for (int i = 0; i < 50; i++) {
            long user = newUser();
            String rid = reserve.reserveRaw(sale.id(), user, "race-" + user).reservationId();
            CountDownLatch go = new CountDownLatch(1);
            Future<LuaResult> pay = pool.submit(() -> { go.await(); return payments.transition(sale.id(), rid, "PAID", "pay_" + user, false, ""); });
            Future<LuaResult> exp = pool.submit(() -> { go.await(); return payments.transition(sale.id(), rid, "EXPIRED", "", false, ""); });
            go.countDown();
            long p = pay.get().code(), e = exp.get().code();
            assertThat(p + e).as("exactly one CAS wins").isEqualTo(1);
            if (p == 1) paidWins++; else expiryWins++;
        }
        pool.shutdown();
        // every expiry returned its unit; every payment kept its unit
        assertThat(stock(sale.id())).isEqualTo(100 - paidWins);
        assertThat(paidWins + expiryWins).isEqualTo(50);
    }

    @Test
    void sweeperCannotExpireAHoldBeforeItIsDue() {
        Sale sale = createSale(5, -1000);
        String rid = reserve.reserveRaw(sale.id(), newUser(), "due-key-1").reservationId();
        LuaResult r = payments.transition(sale.id(), rid, "EXPIRED", "", true, "");
        assertThat(r.code()).isZero();
        assertThat(r.str(1)).isEqualTo("NOT_DUE");
    }

    @Test
    void paidIsIdempotentForTheSamePaymentOnly() {
        Sale sale = createSale(5, -1000);
        String rid = reserve.reserveRaw(sale.id(), newUser(), "paid-key-1").reservationId();
        assertThat(payments.transition(sale.id(), rid, "PAID", "pay_a", false, "").code()).isEqualTo(1);
        assertThat(payments.transition(sale.id(), rid, "PAID", "pay_a", false, "").code()).isEqualTo(2);
        LuaResult other = payments.transition(sale.id(), rid, "PAID", "pay_b", false, "");
        assertThat(other.code()).isZero();
        assertThat(other.str(1)).isEqualTo("PAID_BY_OTHER_PAYMENT");
        assertThat(payments.transition(sale.id(), rid, "EXPIRED", "", false, "").code()).isZero();
        Map<Object, Object> res = redis.template().opsForHash().entries(Keys.res(sale.id(), rid));
        assertThat(res.get("payment_id")).isEqualTo("pay_a");
    }

}
