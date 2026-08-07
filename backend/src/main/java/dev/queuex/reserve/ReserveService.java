package dev.queuex.reserve;

import dev.queuex.auth.TokenService;
import dev.queuex.common.ApiException;
import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import dev.queuex.sale.SaleService;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** The production purchase path: Redis only, one atomic script, no database round trip. */
@Service
public class ReserveService {
    private static final Pattern IDEM_KEY = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    public static final int IDEM_TTL_SECONDS = 600;

    private final RedisOps redis;
    private final Scripts scripts;
    private final TokenService tokens;
    private final SaleService sales;
    private final QueueXMetrics metrics;

    public ReserveService(RedisOps redis, Scripts scripts, TokenService tokens, SaleService sales,
                          QueueXMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.tokens = tokens;
        this.sales = sales;
        this.metrics = metrics;
    }

    public enum Outcome { OK, REPLAY, ALREADY_HAVE_ONE, SOLD_OUT, NOT_READY, PAUSED, ENDED }

    public record Reservation(String reservationId, long expiresAtMs, String result) {}

    public record Raw(Outcome outcome, String reservationId, long expiresAtMs) {}

    public Reservation reserve(long saleId, long userId, String purchaseToken, String idempotencyKey) {
        sales.require(saleId);
        if (idempotencyKey == null || !IDEM_KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Send an Idempotency-Key header (8-64 chars of A-Z a-z 0-9 _ -)");
        }
        if (!tokens.verifyPurchase(purchaseToken, saleId, userId, System.currentTimeMillis())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PURCHASE_TOKEN_INVALID",
                    "Wait for your turn in the queue (or your purchase window expired)");
        }
        Raw r = reserveRaw(saleId, userId, idempotencyKey);
        metrics.reserveResult(r.outcome().name().toLowerCase());
        return switch (r.outcome()) {
            case OK, REPLAY, ALREADY_HAVE_ONE ->
                    new Reservation(r.reservationId(), r.expiresAtMs(), r.outcome().name());
            case SOLD_OUT -> throw new ApiException(HttpStatus.GONE, "SOLD_OUT", "Sold out");
            case ENDED -> throw new ApiException(HttpStatus.GONE, "SALE_ENDED", "The sale has ended");
            case PAUSED -> throw ApiException.retryLater("PAUSED", "Briefly paused, please retry", 2);
            case NOT_READY -> {
                redis.template().opsForValue().set(Keys.recover(saleId), "1");
                throw ApiException.retryLater("NOT_READY", "Sale state is being restored, please retry", 2);
            }
        };
    }

    /** reserve.lua with no token checks. Also used by the benchmark for strategy E. */
    public Raw reserveRaw(long saleId, long userId, String idempotencyKey) {
        String rid = UUID.randomUUID().toString();
        Timer.Sample sample = Timer.start();
        LuaResult r;
        try {
            r = redis.run(scripts.reserve, List.of(Keys.stock(saleId), Keys.buyers(saleId), Keys.holds(saleId),
                            Keys.res(saleId, rid), Keys.events(saleId), Keys.idem(saleId, userId, idempotencyKey),
                            Keys.paused(saleId), Keys.sale(saleId), Keys.admitted(saleId), Keys.stats(saleId)),
                    Long.toString(userId), rid, Integer.toString(IDEM_TTL_SECONDS));
        } finally {
            sample.stop(metrics.reserveLatency("REDIS_LUA"));
        }
        Outcome o = switch ((int) r.code()) {
            case 1 -> Outcome.OK;
            case 3 -> Outcome.REPLAY;
            case 2 -> Outcome.ALREADY_HAVE_ONE;
            case -1 -> Outcome.SOLD_OUT;
            case -3 -> Outcome.NOT_READY;
            case -4 -> Outcome.PAUSED;
            case -6 -> Outcome.ENDED;
            default -> throw new IllegalStateException("reserve.lua returned " + r.code());
        };
        return new Raw(o, r.str(1), Long.parseLong(r.str(2)));
    }
}
