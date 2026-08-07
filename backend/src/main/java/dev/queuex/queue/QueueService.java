package dev.queuex.queue;

import dev.queuex.auth.TokenService;
import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import dev.queuex.metrics.QueueXMetrics;
import dev.queuex.redis.Keys;
import dev.queuex.redis.LuaResult;
import dev.queuex.redis.RedisOps;
import dev.queuex.redis.Scripts;
import dev.queuex.sale.SaleService;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Service
public class QueueService {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final RedisOps redis;
    private final Scripts scripts;
    private final TokenService tokens;
    private final SaleService sales;
    private final QueueXProperties props;
    private final QueueXMetrics metrics;

    public QueueService(RedisOps redis, Scripts scripts, TokenService tokens, SaleService sales,
                        QueueXProperties props, QueueXMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.tokens = tokens;
        this.sales = sales;
        this.props = props;
        this.metrics = metrics;
    }

    public record JoinRequest(String queueToken, String challenge, String solution) {}

    public record JoinResponse(long position, String queueToken, boolean reseated) {}

    public record Serving(long serving, boolean soldOut, boolean paused, long remaining,
                          long admitRate, long queueLength) {}

    public record Admit(String purchaseToken, long expiresAtMs) {}

    public Map<String, Object> challenge(long saleId, long userId) {
        sales.require(saleId);
        int bits = props.queue().powDifficultyBits();
        String nonce = HexFormat.of().formatHex(randomBytes(12));
        String token = tokens.challenge(saleId, userId, nonce, System.currentTimeMillis() + 120_000);
        return Map.of("challenge", token, "difficultyBits", bits);
    }

    public JoinResponse join(long saleId, long userId, JoinRequest req) {
        sales.require(saleId);
        Timer.Sample sample = Timer.start();
        try {
            int bits = props.queue().powDifficultyBits();
            if (bits > 0) {
                String ch = req == null ? null : req.challenge();
                if (!tokens.verifyChallenge(ch, saleId, userId, System.currentTimeMillis())
                        || !ProofOfWork.valid(ch, req.solution(), bits)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "POW_REQUIRED",
                            "Solve the challenge from /queue/challenge first");
                }
            }
            // A user who already holds a signed position keeps it, even if Redis lost the entry.
            String claimed = req == null || req.queueToken() == null ? ""
                    : tokens.verifyQueue(req.queueToken(), saleId, userId).map(String::valueOf).orElse("");

            LuaResult r = redis.run(scripts.join, List.of(Keys.seq(saleId), Keys.pos(saleId), Keys.sale(saleId),
                    Keys.paused(saleId), Keys.qevents(saleId), Keys.soldout(saleId), Keys.stats(saleId)),
                    Long.toString(userId), claimed);
            long code = r.code();
            return switch ((int) code) {
                case 1, 2 -> {
                    long pos = r.asLong(1);
                    yield new JoinResponse(pos, tokens.queue(saleId, userId, pos), code == 2);
                }
                case -5 -> throw new ApiException(HttpStatus.TOO_EARLY, "TOO_EARLY", "The sale has not started",
                        Map.of("startsAtMs", r.asLong(1)), null);
                case -6 -> throw new ApiException(HttpStatus.GONE, "SALE_ENDED", "The sale has ended");
                case -1 -> throw new ApiException(HttpStatus.GONE, "SOLD_OUT", "Sold out");
                case -4 -> throw ApiException.retryLater("PAUSED", "Briefly paused, please wait", 2);
                case -3 -> {
                    redis.template().opsForValue().set(Keys.recover(saleId), "1");
                    throw ApiException.retryLater("NOT_READY", "Sale is starting up, please wait", 2);
                }
                default -> throw new IllegalStateException("join.lua returned " + code);
            };
        } finally {
            sample.stop(metrics.joinLatency());
        }
    }

    public Serving serving(long saleId) {
        sales.require(saleId);
        metrics.servingHit();
        LuaResult r = redis.run(scripts.serving, List.of(Keys.serving(saleId), Keys.soldout(saleId),
                Keys.paused(saleId), Keys.stock(saleId), Keys.rate(saleId), Keys.stats(saleId), Keys.seq(saleId)));
        long serving = r.asLong(0);
        long seq = r.asLong(5);
        return new Serving(serving, r.asLong(1) == 1, r.asLong(2) == 1, Math.max(0, r.asLong(3)),
                r.asLong(4), Math.max(0, seq - serving));
    }

    public Admit admit(long saleId, long userId, String queueToken) {
        sales.require(saleId);
        long position = tokens.verifyQueue(queueToken, saleId, userId).orElseThrow(() ->
                new ApiException(HttpStatus.FORBIDDEN, "BAD_QUEUE_TOKEN", "Queue token is not valid for you"));
        long ttlMs = props.admission().purchaseTokenSeconds() * 1000L;
        LuaResult r = redis.run(scripts.claim, List.of(Keys.serving(saleId), Keys.admitted(saleId), Keys.ticks(saleId),
                Keys.tickClaims(saleId), Keys.paused(saleId), Keys.qevents(saleId), Keys.soldout(saleId)),
                Long.toString(userId), Long.toString(position), Long.toString(ttlMs));
        return switch ((int) r.code()) {
            case 1, 2 -> {
                long exp = r.asLong(1);
                yield new Admit(tokens.purchase(saleId, userId, exp), exp);
            }
            case 0 -> throw new ApiException(HttpStatus.CONFLICT, "NOT_YOUR_TURN", "Not your turn yet",
                    Map.of("serving", r.asLong(1), "position", position), null);
            case -1 -> throw new ApiException(HttpStatus.GONE, "SOLD_OUT", "Sold out");
            case -4 -> throw ApiException.retryLater("PAUSED", "Briefly paused, please wait", 2);
            default -> throw new IllegalStateException("claim.lua returned " + r.code());
        };
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
