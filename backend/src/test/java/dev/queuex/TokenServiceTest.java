package dev.queuex;

import dev.queuex.auth.TokenService;
import dev.queuex.config.QueueXProperties;
import dev.queuex.queue.ProofOfWork;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TokenServiceTest {
    private static TokenService tokens(String secret) {
        return new TokenService(new QueueXProperties("t", secret, "a", "w", false, "", "", "", false, false, false,
                null, null, null, null, null));
    }

    private final TokenService tokens = tokens("unit-test-secret-0123456789abcdef0123");

    @Test
    void queueTokenRoundTripsOnlyForItsOwner() {
        String t = tokens.queue(42, 7, 3150);
        assertThat(tokens.verifyQueue(t, 42, 7)).contains(3150L);
        assertThat(tokens.verifyQueue(t, 42, 8)).isEmpty();   // another user
        assertThat(tokens.verifyQueue(t, 43, 7)).isEmpty();   // another sale
    }

    @Test
    void tamperedOrForeignTokensAreRejected() {
        String t = tokens.queue(42, 7, 3150);
        String better = tokens("attacker-secret-0123456789abcdef01234").queue(42, 7, 1);
        assertThat(tokens.verifyQueue(better, 42, 7)).isEmpty();
        String flipped = t.substring(0, 3) + (t.charAt(3) == 'A' ? 'B' : 'A') + t.substring(4);
        assertThat(tokens.verifyQueue(flipped, 42, 7)).isEmpty();
        assertThat(tokens.verifyQueue("garbage", 42, 7)).isEmpty();
        assertThat(tokens.verifyQueue(null, 42, 7)).isEmpty();
    }

    @Test
    void tokenTypesCannotBeSwapped() {
        String session = tokens.session(7, Long.MAX_VALUE);
        assertThat(tokens.verifyPurchase(session, 42, 7, 0)).isFalse();
        String purchase = tokens.purchase(42, 7, Long.MAX_VALUE);
        assertThat(tokens.verifySession(purchase, 0)).isEmpty();
    }

    @Test
    void expiredTokensAreRejected() {
        long now = System.currentTimeMillis();
        assertThat(tokens.verifyPurchase(tokens.purchase(42, 7, now - 1), 42, 7, now)).isFalse();
        assertThat(tokens.verifyPurchase(tokens.purchase(42, 7, now + 60_000), 42, 7, now)).isTrue();
        assertThat(tokens.verifySession(tokens.session(7, now - 1), now)).isEmpty();
    }

    @Test
    void proofOfWorkIsCheckedAndSolvable() {
        String ch = tokens.challenge(42, 7, "abc", Long.MAX_VALUE);
        String solution = ProofOfWork.solve(ch, 12);
        assertThat(ProofOfWork.valid(ch, solution, 12)).isTrue();
        assertThat(ProofOfWork.valid(ch, "not-it", 12)).isFalse();
        assertThat(ProofOfWork.valid(ch, null, 0)).isTrue(); // disabled
    }
}
