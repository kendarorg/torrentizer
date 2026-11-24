package com.torrentizer.poll;

import java.util.Random;

/** Pure scheduling rules: adaptive per-hash interval, jitter, random start spread and the watch window. */
public final class PollSchedule {
    private PollSchedule() {}

    /** Frequent after any recent peer, slower for empty hashes, slowest after hours of silence. */
    public static long hashIntervalMs(long now, Watch w, PollSettings s) {
        long lastActivity = w.lastPeerAt();
        if (lastActivity > 0 && now - lastActivity < s.silentAfterMs()) return s.activeMs();
        long since = now - Math.max(lastActivity, w.addedAt);
        return since < s.silentAfterMs() ? s.idleMs() : s.silentMs();
    }

    /** +-10% so polls never line up. */
    public static long jitter(long ms, Random r) {
        return ms + (long) ((r.nextDouble() * 0.2 - 0.1) * ms);
    }

    /** Random delay before the first poll of a new hash. */
    public static long startDelayMs(PollSettings s, Random r) {
        return s.startSpreadMs() <= 0 ? 0 : (long) (r.nextDouble() * s.startSpreadMs());
    }

    /** Random watch window between the configured minimum and maximum. */
    public static long watchWindowMs(PollSettings s, Random r) {
        return s.watchMinMs() + (long) (r.nextDouble() * (s.watchMaxMs() - s.watchMinMs()));
    }

    /** Smallest gap between two requests to one tracker: its hard minimum, else a quarter of its interval, capped. */
    public static long trackerFloorMs(int intervalSec, int minIntervalSec, PollSettings s) {
        long ms = minIntervalSec > 0 ? minIntervalSec * 1000L : intervalSec * 250L;
        return Math.min(ms, s.trackerIntervalCapMs());
    }
}
