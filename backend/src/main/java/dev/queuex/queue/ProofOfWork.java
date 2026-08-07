package dev.queuex.queue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** sha256(challenge + ":" + solution) must start with `bits` zero bits. Cheap for one human, costly for 10k bots. */
public final class ProofOfWork {
    private ProofOfWork() {}

    public static boolean valid(String challenge, String solution, int bits) {
        if (bits <= 0) return true;
        if (challenge == null || solution == null || solution.length() > 32) return false;
        return leadingZeroBits(sha256(challenge + ":" + solution)) >= bits;
    }

    /** Brute-force solver, used by tests and load scripts. */
    public static String solve(String challenge, int bits) {
        for (long n = 0; ; n++) {
            String s = Long.toString(n);
            if (valid(challenge, s, bits)) return s;
        }
    }

    static int leadingZeroBits(byte[] h) {
        int bits = 0;
        for (byte b : h) {
            if (b == 0) { bits += 8; continue; }
            return bits + Integer.numberOfLeadingZeros(b & 0xff) - 24;
        }
        return bits;
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
