package com.torrentizer.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Sizes {
    private static final Pattern P = Pattern.compile("([0-9]+(?:[.,][0-9]+)?)\\s*([KMGT]?)i?B", Pattern.CASE_INSENSITIVE);

    private Sizes() {}

    /** Parses "3.8 GB" / "700 MiB" into bytes; 0 if unparseable. */
    public static long parse(String s) {
        if (s == null) return 0;
        Matcher m = P.matcher(s.trim());
        if (!m.find()) return 0;
        double n = Double.parseDouble(m.group(1).replace(',', '.'));
        long mult = switch (m.group(2).toUpperCase(Locale.ROOT)) {
            case "K" -> 1L << 10;
            case "M" -> 1L << 20;
            case "G" -> 1L << 30;
            case "T" -> 1L << 40;
            default -> 1L;
        };
        return (long) (n * mult);
    }

    public static String format(long bytes) {
        if (bytes <= 0) return "?";
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = bytes;
        int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return i == 0 ? bytes + " B" : String.format(Locale.ROOT, "%.1f %s", v, u[i]);
    }
}
