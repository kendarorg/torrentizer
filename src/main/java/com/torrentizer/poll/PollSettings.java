package com.torrentizer.poll;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Polling tunables, all in milliseconds internally. Stored as strings in the settings table (seconds / hours).
 * autoCheckMinutes: how often stalled groups are updated and rechecked (0 = off).
 * active: hashes that showed peers recently; idle: empty hashes; silent: no peer for silentAfter.
 */
public record PollSettings(long activeMs, long idleMs, long silentMs, long silentAfterMs, long startSpreadMs,
                           long watchMinMs, long watchMaxMs, int maxFailures, long backoffBaseMs, long backoffMaxMs,
                           long trackerIntervalCapMs, long requestTimeoutMs, long autoCheckMs) {
    private static final long SEC = 1000, MIN = 60_000, HOUR = 3_600_000;

    public static PollSettings defaults() {
        return new PollSettings(300 * SEC, 600 * SEC, 900 * SEC, 2 * HOUR, 30 * SEC, 6 * HOUR, 12 * HOUR, 8, 60 * SEC, 6 * HOUR,
                900 * SEC, 10 * SEC, 45 * MIN);
    }

    /** Defaults overridden by the given values (unknown or unparsable keys ignored); throws IllegalArgumentException if inconsistent. */
    public static PollSettings fromMap(Map<String, String> m) {
        PollSettings d = defaults();
        PollSettings s = new PollSettings(
                ms(m, "pollActiveSec", d.activeMs, SEC), ms(m, "pollIdleSec", d.idleMs, SEC), ms(m, "pollSilentSec", d.silentMs, SEC),
                ms(m, "silentAfterHours", d.silentAfterMs, HOUR), ms(m, "startSpreadSec", d.startSpreadMs, SEC),
                ms(m, "watchMinHours", d.watchMinMs, HOUR), ms(m, "watchMaxHours", d.watchMaxMs, HOUR),
                (int) ms(m, "trackerMaxFailures", d.maxFailures, 1), ms(m, "backoffBaseSec", d.backoffBaseMs, SEC),
                ms(m, "backoffMaxSec", d.backoffMaxMs, SEC), ms(m, "trackerIntervalCapSec", d.trackerIntervalCapMs, SEC),
                ms(m, "requestTimeoutSec", d.requestTimeoutMs, SEC), ms(m, "autoCheckMinutes", d.autoCheckMs, MIN));
        if (s.activeMs < SEC || s.idleMs < SEC || s.silentMs < SEC) throw new IllegalArgumentException("polling intervals must be at least 1 second");
        if (s.watchMinMs <= 0 || s.watchMaxMs < s.watchMinMs) throw new IllegalArgumentException("watch window: max must be >= min > 0");
        if (s.maxFailures < 1) throw new IllegalArgumentException("trackerMaxFailures must be >= 1");
        if (s.backoffBaseMs < SEC || s.backoffMaxMs < s.backoffBaseMs) throw new IllegalArgumentException("backoff: max must be >= base >= 1 second");
        if (s.autoCheckMs < 0) throw new IllegalArgumentException("autoCheckMinutes cannot be negative (0 = off)");
        if (s.startSpreadMs < 0 || s.requestTimeoutMs < SEC) throw new IllegalArgumentException("invalid spread or timeout");
        return s;
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("pollActiveSec", String.valueOf(activeMs / SEC));
        m.put("pollIdleSec", String.valueOf(idleMs / SEC));
        m.put("pollSilentSec", String.valueOf(silentMs / SEC));
        m.put("silentAfterHours", String.valueOf(silentAfterMs / HOUR));
        m.put("startSpreadSec", String.valueOf(startSpreadMs / SEC));
        m.put("watchMinHours", String.valueOf(watchMinMs / HOUR));
        m.put("watchMaxHours", String.valueOf(watchMaxMs / HOUR));
        m.put("trackerMaxFailures", String.valueOf(maxFailures));
        m.put("backoffBaseSec", String.valueOf(backoffBaseMs / SEC));
        m.put("backoffMaxSec", String.valueOf(backoffMaxMs / SEC));
        m.put("trackerIntervalCapSec", String.valueOf(trackerIntervalCapMs / SEC));
        m.put("requestTimeoutSec", String.valueOf(requestTimeoutMs / SEC));
        m.put("autoCheckMinutes", String.valueOf(autoCheckMs / MIN));
        return m;
    }

    private static long ms(Map<String, String> m, String key, long def, long unit) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        try {
            double d = Double.parseDouble(v.trim());
            return (long) (d * unit);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid number for " + key);
        }
    }
}
