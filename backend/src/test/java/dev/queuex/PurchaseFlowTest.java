package dev.queuex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.queuex.common.Hmac;
import dev.queuex.config.QueueXProperties;
import dev.queuex.expiry.ExpirySweeper;
import dev.queuex.payment.RefundWorker;
import dev.queuex.reconcile.Reconciler;
import dev.queuex.redis.Keys;
import dev.queuex.sale.Sale;
import dev.queuex.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@AutoConfigureMockMvc
class PurchaseFlowTest extends IntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired QueueXProperties props;
    @Autowired RefundWorker refunds;
    @Autowired Reconciler reconciler;
    @Autowired ExpirySweeper sweeper;

    @Test
    void fullJourneyChargesExactlyOnce() throws Exception {
        Sale sale = createSale(5, -1000);
        String session = register();
        String base = "/api/sales/" + sale.id();

        JsonNode joined = call(post(base + "/queue/join"), session, 200);
        JsonNode joinedAgain = call(post(base + "/queue/join"), session, 200);
        assertThat(joinedAgain.get("position").asLong()).isEqualTo(joined.get("position").asLong());
        String queueToken = joined.get("queueToken").asText();

        String admitBody = "{\"queueToken\":\"" + queueToken + "\"}";
        assertThat(call(post(base + "/queue/admit").content(admitBody), session, 409).get("error").asText())
                .isEqualTo("NOT_YOUR_TURN");
        admission.tick(sale);
        JsonNode serving = call(get(base + "/queue/serving"), null, 200);
        assertThat(serving.get("serving").asLong()).isGreaterThanOrEqualTo(joined.get("position").asLong());
        String purchase = call(post(base + "/queue/admit").content(admitBody), session, 200).get("purchaseToken").asText();

        // reserve: double-click and retry with a new key both give back the one reservation
        call(post(base + "/reserve").header("Idempotency-Key", "attempt-0001"), session, 403); // no purchase token
        JsonNode r1 = call(post(base + "/reserve").header("X-Purchase-Token", purchase).header("Idempotency-Key", "attempt-0001"), session, 200);
        JsonNode r2 = call(post(base + "/reserve").header("X-Purchase-Token", purchase).header("Idempotency-Key", "attempt-0001"), session, 200);
        JsonNode r3 = call(post(base + "/reserve").header("X-Purchase-Token", purchase).header("Idempotency-Key", "attempt-0002"), session, 200);
        String rid = r1.get("reservationId").asText();
        assertThat(r1.get("result").asText()).isEqualTo("OK");
        assertThat(r2.get("result").asText()).isEqualTo("REPLAY");
        assertThat(r3.get("result").asText()).isEqualTo("ALREADY_HAVE_ONE");
        assertThat(r2.get("reservationId").asText()).isEqualTo(rid);
        assertThat(r3.get("reservationId").asText()).isEqualTo(rid);
        assertThat(stock(sale.id())).isEqualTo(4);

        String paymentId = call(post(base + "/reservations/" + rid + "/checkout"), session, 200).get("paymentId").asText();
        assertThat(call(post(base + "/reservations/" + rid + "/checkout"), session, 200).get("paymentId").asText()).isEqualTo(paymentId);

        GATEWAY.setStatus(paymentId, "captured");
        String event = captured("evt-" + UUID.randomUUID(), paymentId, rid, 999_900);
        assertThat(webhook(event).get("status").asText()).isEqualTo("ok");
        assertThat(webhook(event).get("status").asText()).isEqualTo("duplicate");
        webhook(captured("evt-" + UUID.randomUUID(), paymentId, rid, 999_900)); // same payment, new event id

        assertThat(call(get(base + "/reservations/" + rid), session, 200).get("status").asText()).isEqualTo("PAID");
        drain(sale.id());
        assertThat(count("SELECT count(*) FROM payments WHERE gateway_payment_id = ? AND status = 'CAPTURED'", paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE reservation_id = ?::uuid", String.class, rid)).isEqualTo("PAID");

        Reconciler.Report report = reconciler.run(sale.id());
        assertThat(report.violations()).as(report.checks().toString()).isZero();
    }

    @Test
    void theServerClockDecidesWhenTheSaleStarts() throws Exception {
        Sale sale = createSale(5, 3_600_000);
        JsonNode err = call(post("/api/sales/" + sale.id() + "/queue/join"), register(), 425);
        assertThat(err.get("error").asText()).isEqualTo("TOO_EARLY");
    }

    @Test
    void forgedOrStaleWebhooksAreRejected() throws Exception {
        String body = captured("evt-forged", "pay_forged", UUID.randomUUID().toString(), 1);
        String ts = Long.toString(System.currentTimeMillis() / 1000);
        mvc.perform(post("/api/webhooks/payments").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Gateway-Timestamp", ts).header("X-Gateway-Signature", "00ff"))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(401));
        String old = Long.toString(System.currentTimeMillis() / 1000 - 3600);
        mvc.perform(post("/api/webhooks/payments").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Gateway-Timestamp", old)
                        .header("X-Gateway-Signature", Hmac.sha256Hex(props.webhookSecret(), old + "." + body)))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(401));
    }

    @Test
    void aPaymentThatLosesToExpiryIsRefunded() throws Exception {
        Sale sale = createSale(5, -1000);
        long user = newUser();
        String rid = reserve.reserveRaw(sale.id(), user, "late-" + user).reservationId();
        String paymentId = (String) payments.checkout(sale.id(), user, rid).get("paymentId");
        assertThat(payments.transition(sale.id(), rid, "EXPIRED", "", false, "").code()).isEqualTo(1);
        assertThat(stock(sale.id())).isEqualTo(5);

        GATEWAY.setStatus(paymentId, "captured");
        webhook(captured("evt-" + UUID.randomUUID(), paymentId, rid, 999_900));
        assertThat(jdbc.queryForObject("SELECT status || ':' || refund_reason FROM payments WHERE gateway_payment_id = ?",
                String.class, paymentId)).isEqualTo("REFUND_PENDING:LOST_TO_EXPIRED");

        refunds.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE gateway_payment_id = ?", String.class, paymentId))
                .isEqualTo("REFUNDED");
        assertThat(GATEWAY.payments.get(paymentId).status()).isEqualTo("refunded");
        assertThat(stock(sale.id())).as("the pair was never sold twice").isEqualTo(5);
    }

    @Test
    void refundsAreRetriedUntilTheGatewayAccepts() throws Exception {
        Sale sale = createSale(5, -1000);
        long user = newUser();
        String rid = reserve.reserveRaw(sale.id(), user, "retry-" + user).reservationId();
        String paymentId = (String) payments.checkout(sale.id(), user, rid).get("paymentId");
        payments.transition(sale.id(), rid, "EXPIRED", "", false, "");
        GATEWAY.setStatus(paymentId, "captured");
        webhook(captured("evt-" + UUID.randomUUID(), paymentId, rid, 999_900));

        GATEWAY.failRefunds = true;
        try {
            refunds.runOnce();
            assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE gateway_payment_id = ?", String.class, paymentId))
                    .isEqualTo("REFUND_PENDING");
        } finally {
            GATEWAY.failRefunds = false;
        }
        jdbc.update("UPDATE payments SET updated_at = now() - interval '1 hour' WHERE gateway_payment_id = ?", paymentId);
        refunds.runOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE gateway_payment_id = ?", String.class, paymentId))
                .isEqualTo("REFUNDED");
    }

    @Test
    void aBuyerWhoPaidOnTimeIsNotExpiredWhenTheWebhookIsLate() {
        Sale sale = createSale(5, -1000);
        long user = newUser();
        String rid = reserve.reserveRaw(sale.id(), user, "ontime-" + user).reservationId();
        String paymentId = (String) payments.checkout(sale.id(), user, rid).get("paymentId");
        makeDue(sale.id(), rid);

        GATEWAY.setStatus(paymentId, "processing");
        sweeper.runOnce(sale.id());
        assertThat(redis.template().opsForHash().get(Keys.res(sale.id(), rid), "status")).isEqualTo("HOLD");

        GATEWAY.setStatus(paymentId, "captured"); // gateway captured; webhook still missing
        sweeper.runOnce(sale.id());
        assertThat(redis.template().opsForHash().get(Keys.res(sale.id(), rid), "status")).isEqualTo("PAID");
        assertThat(count("SELECT count(*) FROM payments WHERE gateway_payment_id = ? AND status = 'CAPTURED'", paymentId)).isEqualTo(1);
    }

    @Test
    void anUnpaidHoldIsReturnedToStock() {
        Sale sale = createSale(5, -1000);
        String rid = reserve.reserveRaw(sale.id(), newUser(), "unpaid-" + sale.id()).reservationId();
        assertThat(stock(sale.id())).isEqualTo(4);
        makeDue(sale.id(), rid);
        assertThat(sweeper.runOnce(sale.id())).isEqualTo(1);
        assertThat(stock(sale.id())).isEqualTo(5);
        drain(sale.id());
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE reservation_id = ?::uuid", String.class, rid)).isEqualTo("EXPIRED");
        assertThat(count("SELECT live FROM sale_ledger WHERE sale_id = ?", sale.id())).isZero();
    }

    @Test
    void aPaymentWeNeverAskedForIsRefunded() throws Exception {
        webhook(captured("evt-" + UUID.randomUUID(), "pay_unknown_1", UUID.randomUUID().toString(), 500));
        assertThat(jdbc.queryForObject("SELECT status || ':' || refund_reason FROM payments WHERE gateway_payment_id = ?",
                String.class, "pay_unknown_1")).isEqualTo("REFUND_PENDING:UNKNOWN_PAYMENT");
    }

    // ---------------------------------------------------------------- helpers

    /** Pretend the 5-minute hold ran out one second ago. */
    private void makeDue(long saleId, String rid) {
        long due = redis.nowMs() - 1000;
        redis.template().opsForHash().put(Keys.res(saleId, rid), "expires_at", Long.toString(due));
        redis.template().opsForZSet().add(Keys.holds(saleId), rid, due);
    }

    private String register() throws Exception {
        String name = "u" + UUID.randomUUID().toString().substring(0, 12);
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + name + "\",\"password\":\"correct-horse\"}")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString()).get("token").asText();
    }

    private JsonNode call(MockHttpServletRequestBuilder req, String session, int expectStatus) throws Exception {
        req.contentType(MediaType.APPLICATION_JSON);
        if (session != null) req.header("Authorization", "Bearer " + session);
        MvcResult r = mvc.perform(req).andReturn();
        String body = r.getResponse().getContentAsString();
        assertThat(r.getResponse().getStatus()).as(body).isEqualTo(expectStatus);
        return json.readTree(body.isEmpty() ? "{}" : body);
    }

    private static String captured(String eventId, String paymentId, String rid, long amount) {
        return "{\"event_id\":\"" + eventId + "\",\"type\":\"payment.captured\",\"payment_id\":\"" + paymentId
                + "\",\"reference\":\"" + rid + "\",\"amount\":" + amount + ",\"captured_at\":" + System.currentTimeMillis() + "}";
    }

    private JsonNode webhook(String body) throws Exception {
        String ts = Long.toString(System.currentTimeMillis() / 1000);
        MvcResult r = mvc.perform(post("/api/webhooks/payments").contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Gateway-Timestamp", ts)
                .header("X-Gateway-Signature", Hmac.sha256Hex(props.webhookSecret(), ts + "." + body))).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString());
    }
}
