package com.lwe.backend.scheduler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Seeded resolution (ADR 0004 decision 2). Pure functions, so a replay can recompute every recorded draw from its
 * stored inputs (AC05). Changing the algorithm requires a new algorithm version and an ADR.
 */
public final class SeededDraws {

    public static final int ALGORITHM_VERSION = 1;
    public static final int MIN_PROBABILITY = 5;
    public static final int MAX_PROBABILITY = 95;

    private SeededDraws() {
    }

    /** A value in 0 to 99 from SHA-256 of algorithm version, world seed, stable action ID and draw index. */
    public static int draw(long worldSeed, String actionId, int drawIndex) {
        String input = ALGORITHM_VERSION + "|" + worldSeed + "|" + actionId + "|" + drawIndex;
        byte[] digest = sha256(input.getBytes(StandardCharsets.UTF_8));
        long value = ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        return (int) Long.remainderUnsigned(value, 100L);
    }

    /** clamp(50 + capability - difficulty + modifiers, 5, 95), as drafted in docs/simulation/engine.md. */
    public static int probability(int capability, int difficulty, int modifiers) {
        int raw = 50 + capability - difficulty + modifiers;
        return Math.max(MIN_PROBABILITY, Math.min(MAX_PROBABILITY, raw));
    }

    public static boolean succeeds(int draw, int probability) {
        return draw < probability;
    }

    public static String sha256Hex(String text) {
        return HexFormat.of().formatHex(sha256(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required by the JVM", ex);
        }
    }
}
