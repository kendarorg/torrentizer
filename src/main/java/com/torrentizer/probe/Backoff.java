package com.torrentizer.probe;

/** Growing retry delays: base, 2x base, 4x base ... capped. */
public final class Backoff {
    private Backoff() {}

    /** Delay before the next try after {@code attempt} tries in a row (attempt >= 1). */
    public static long delay(int attempt, long baseMs, long maxMs) {
        long d = baseMs;
        for (int i = 1; i < attempt && d < maxMs; i++) d = d > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : d * 2;
        return Math.min(d, maxMs);
    }
}
