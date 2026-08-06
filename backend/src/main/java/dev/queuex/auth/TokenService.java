package dev.queuex.auth;

import dev.queuex.common.Hmac;
import dev.queuex.config.QueueXProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

/**
 * Compact HMAC-SHA256 signed tokens: base64url(payload) "." base64url(mac).
 * The payload starts with a type letter (S session, Q queue, P purchase, C challenge), so a token
 * of one kind can never be replayed as another.
 */
@Component
public class TokenService {
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();
    private final byte[] key;

    public TokenService(QueueXProperties props) {
        this.key = props.tokenSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String sign(String... parts) {
        String payload = String.join("|", parts);
        byte[] p = payload.getBytes(StandardCharsets.UTF_8);
        return ENC.encodeToString(p) + "." + ENC.encodeToString(Hmac.sha256(key, p));
    }

    /** Returns the payload fields if the signature is valid and the type matches. */
    public Optional<String[]> verify(String token, String type) {
        if (token == null || token.length() > 512) return Optional.empty();
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) return Optional.empty();
        try {
            byte[] p = DEC.decode(token.substring(0, dot));
            byte[] mac = DEC.decode(token.substring(dot + 1));
            if (!MessageDigest.isEqual(mac, Hmac.sha256(key, p))) return Optional.empty();
            String[] parts = new String(p, StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length == 0 || !parts[0].equals(type)) return Optional.empty();
            return Optional.of(parts);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    // ---- typed helpers ----

    public String session(long userId, long expMs) {
        return sign("S", Long.toString(userId), Long.toString(expMs));
    }

    public Optional<Long> verifySession(String token, long nowMs) {
        return verify(token, "S").filter(p -> p.length == 3 && Long.parseLong(p[2]) > nowMs)
                .map(p -> Long.parseLong(p[1]));
    }

    public String queue(long saleId, long userId, long position) {
        return sign("Q", Long.toString(saleId), Long.toString(userId), Long.toString(position));
    }

    /** Position from a queue token, only if it was issued to this user for this sale. */
    public Optional<Long> verifyQueue(String token, long saleId, long userId) {
        return verify(token, "Q").filter(p -> p.length == 4
                        && p[1].equals(Long.toString(saleId)) && p[2].equals(Long.toString(userId)))
                .map(p -> Long.parseLong(p[3]));
    }

    public String purchase(long saleId, long userId, long expMs) {
        return sign("P", Long.toString(saleId), Long.toString(userId), Long.toString(expMs));
    }

    public boolean verifyPurchase(String token, long saleId, long userId, long nowMs) {
        return verify(token, "P").filter(p -> p.length == 4
                && p[1].equals(Long.toString(saleId)) && p[2].equals(Long.toString(userId))
                && Long.parseLong(p[3]) > nowMs).isPresent();
    }

    public String challenge(long saleId, long userId, String nonce, long expMs) {
        return sign("C", Long.toString(saleId), Long.toString(userId), nonce, Long.toString(expMs));
    }

    public boolean verifyChallenge(String token, long saleId, long userId, long nowMs) {
        return verify(token, "C").filter(p -> p.length == 5
                && p[1].equals(Long.toString(saleId)) && p[2].equals(Long.toString(userId))
                && Long.parseLong(p[4]) > nowMs).isPresent();
    }
}
