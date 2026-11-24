package com.torrentizer.probe;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Probe tunables. Conservative defaults: the real limits come from the router and the VPN, and adaptive tuning of the
 * connection budget comes later. Stored as strings in the settings table (seconds where named so).
 */
public record ProbeSettings(int globalConnections, int hashConnections, int connectTimeoutMs, int readTimeoutMs, int sessionTimeoutMs,
                            long backoffBaseMs, long backoffMaxMs, int maxAttempts, int seedTarget, int maxPeersPerHash) {
    private static final long SEC = 1000;

    public static ProbeSettings defaults() {
        return new ProbeSettings(200, 8, 4000, 8000, 25_000, 60 * SEC, 6 * 3600 * SEC, 5, 3, 1000);
    }

    /** Defaults overridden by the given values (unknown keys ignored); throws IllegalArgumentException if inconsistent. */
    public static ProbeSettings fromMap(Map<String, String> m) {
        ProbeSettings d = defaults();
        ProbeSettings s = new ProbeSettings(
                (int) num(m, "probeGlobalConnections", d.globalConnections, 1), (int) num(m, "probeHashConnections", d.hashConnections, 1),
                (int) num(m, "probeConnectTimeoutMs", d.connectTimeoutMs, 1), d.readTimeoutMs,
                (int) num(m, "probeSessionTimeoutSec", d.sessionTimeoutMs, SEC), num(m, "probeBackoffBaseSec", d.backoffBaseMs, SEC),
                num(m, "probeBackoffMaxSec", d.backoffMaxMs, SEC), (int) num(m, "probeMaxAttempts", d.maxAttempts, 1),
                (int) num(m, "probeSeedTarget", d.seedTarget, 1), d.maxPeersPerHash);
        if (s.globalConnections < 1 || s.hashConnections < 1) throw new IllegalArgumentException("connection limits must be at least 1");
        if (s.hashConnections > s.globalConnections) throw new IllegalArgumentException("per-hash limit cannot exceed the global limit");
        if (s.connectTimeoutMs < 200 || s.sessionTimeoutMs < 1000) throw new IllegalArgumentException("probe timeouts too short");
        if (s.backoffBaseMs < SEC || s.backoffMaxMs < s.backoffBaseMs) throw new IllegalArgumentException("probe backoff: max must be >= base >= 1 second");
        if (s.maxAttempts < 1 || s.seedTarget < 1) throw new IllegalArgumentException("probeMaxAttempts and probeSeedTarget must be >= 1");
        return s;
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("probeGlobalConnections", String.valueOf(globalConnections));
        m.put("probeHashConnections", String.valueOf(hashConnections));
        m.put("probeConnectTimeoutMs", String.valueOf(connectTimeoutMs));
        m.put("probeSessionTimeoutSec", String.valueOf(sessionTimeoutMs / SEC));
        m.put("probeBackoffBaseSec", String.valueOf(backoffBaseMs / SEC));
        m.put("probeBackoffMaxSec", String.valueOf(backoffMaxMs / SEC));
        m.put("probeMaxAttempts", String.valueOf(maxAttempts));
        m.put("probeSeedTarget", String.valueOf(seedTarget));
        return m;
    }

    private static long num(Map<String, String> m, String key, long def, long unit) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        try {
            return (long) (Double.parseDouble(v.trim()) * unit);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid number for " + key);
        }
    }
}
