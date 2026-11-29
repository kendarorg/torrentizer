package com.torrentizer.util;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class InfoHash {
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{40}");
    private static final Pattern B32 = Pattern.compile("[A-Za-z2-7]{32}");
    private static final Pattern BTIH = Pattern.compile("xt=urn:btih:([^&]+)", Pattern.CASE_INSENSITIVE);
    private static final String ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private InfoHash() {}

    /** Returns a 40-char lowercase hex hash, or null if the input is not a valid hex/base32 hash. */
    public static String normalize(String s) {
        if (s == null) return null;
        s = s.trim();
        if (HEX.matcher(s).matches()) return s.toLowerCase(Locale.ROOT);
        if (B32.matcher(s).matches()) return base32ToHex(s.toUpperCase(Locale.ROOT));
        return null;
    }

    public static String fromMagnet(String magnet) {
        if (magnet == null) return null;
        Matcher m = BTIH.matcher(magnet);
        if (!m.find()) return null;
        return normalize(URLDecoder.decode(m.group(1), StandardCharsets.UTF_8));
    }

    /** Tracker URLs ("tr" parameters) of a magnet link; empty if none. */
    public static List<String> trackersFromMagnet(String magnet) {
        List<String> out = new ArrayList<>();
        if (magnet == null) return out;
        int q = magnet.indexOf('?');
        if (q < 0) return out;
        for (String part : magnet.substring(q + 1).split("&")) {
            if (!part.startsWith("tr=")) continue;
            try {
                String t = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8).trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            } catch (IllegalArgumentException ignored) {}
        }
        return out;
    }

    private static String base32ToHex(String s) {
        StringBuilder bits = new StringBuilder();
        for (char c : s.toCharArray()) {
            String b = Integer.toBinaryString(ALPHA.indexOf(c));
            bits.append("0".repeat(5 - b.length())).append(b);
        }
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i + 8 <= bits.length(); i += 8) {
            hex.append(String.format("%02x", Integer.parseInt(bits.substring(i, i + 8), 2)));
        }
        return hex.toString();
    }

    public static boolean isEmpty(String hex) {
        return hex != null && hex.chars().allMatch(c -> c == '0');
    }
}
