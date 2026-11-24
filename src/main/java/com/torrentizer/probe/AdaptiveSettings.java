package com.torrentizer.probe;

import java.util.LinkedHashMap;
import java.util.Map;

/** Settings of the adaptive connection limit: on/off and the bounds it stays within. */
public record AdaptiveSettings(boolean adaptive, int min, int max) {
    public static AdaptiveSettings defaults() { return new AdaptiveSettings(true, 50, 1000); }

    public static AdaptiveSettings fromMap(Map<String, String> m) {
        AdaptiveSettings d = defaults();
        AdaptiveSettings s = new AdaptiveSettings(bool(m, "connectionsAdaptive", d.adaptive), num(m, "connectionsMin", d.min), num(m, "connectionsMax", d.max));
        if (s.min < 1 || s.max < s.min) throw new IllegalArgumentException("connections: max must be >= min >= 1");
        return s;
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("connectionsAdaptive", String.valueOf(adaptive));
        m.put("connectionsMin", String.valueOf(min));
        m.put("connectionsMax", String.valueOf(max));
        return m;
    }

    public ConnectionBudget.Policy policy() { return new ConnectionBudget.Policy(adaptive, min, max); }

    public static boolean bool(Map<String, String> m, String key, boolean def) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        return switch (v.trim().toLowerCase()) {
            case "true", "1", "yes", "on" -> true;
            case "false", "0", "no", "off" -> false;
            default -> throw new IllegalArgumentException("invalid boolean for " + key);
        };
    }

    public static int num(Map<String, String> m, String key, int def) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        try {
            return (int) Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid number for " + key);
        }
    }
}
