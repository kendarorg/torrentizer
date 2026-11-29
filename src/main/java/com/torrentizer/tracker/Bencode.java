package com.torrentizer.tracker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal bencode decoder: Long, byte[], List and Map (keys as ISO-8859-1 strings, so binary keys survive). */
public final class Bencode {
    private final byte[] b;
    private int i;

    private Bencode(byte[] b) { this.b = b; }

    public static Object decode(byte[] data) throws IOException {
        try {
            return new Bencode(data).value(0);
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            throw new IOException("bad bencode: " + e.getMessage());
        }
    }

    /** A decoded value plus the offset just after it, for payloads where raw bytes follow a bencoded dictionary. */
    public record Prefix(Object value, int end) {}

    public static Prefix decodePrefix(byte[] data) throws IOException {
        try {
            Bencode d = new Bencode(data);
            Object v = d.value(0);
            return new Prefix(v, d.i);
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            throw new IOException("bad bencode: " + e.getMessage());
        }
    }

    /** Encodes Number, byte[], String (UTF-8), List and Map (keys sorted, as the format requires). */
    public static byte[] encode(Object o) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        write(out, o);
        return out.toByteArray();
    }

    private static void write(java.io.ByteArrayOutputStream out, Object o) {
        if (o instanceof Number n) {
            out.writeBytes(("i" + n.longValue() + "e").getBytes(StandardCharsets.ISO_8859_1));
        } else if (o instanceof byte[] b) {
            out.writeBytes((b.length + ":").getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(b);
        } else if (o instanceof String s) {
            write(out, s.getBytes(StandardCharsets.UTF_8));
        } else if (o instanceof List<?> l) {
            out.write('l');
            for (Object x : l) write(out, x);
            out.write('e');
        } else if (o instanceof Map<?, ?> m) {
            out.write('d');
            // keys are ISO-8859-1 strings when decoded; sort their raw bytes
            java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
            for (var e : m.entrySet()) sorted.put(String.valueOf(e.getKey()), e.getValue());
            for (var e : sorted.entrySet()) {
                write(out, e.getKey().getBytes(StandardCharsets.UTF_8));
                write(out, e.getValue());
            }
            out.write('e');
        } else throw new IllegalArgumentException("cannot bencode " + o);
    }

    private Object value(int depth) throws IOException {
        if (depth > 32) throw new IOException("bencode too deep");
        byte c = b[i];
        if (c == 'i') {
            int e = indexOf((byte) 'e');
            long v = Long.parseLong(new String(b, i + 1, e - i - 1, StandardCharsets.ISO_8859_1));
            i = e + 1;
            return v;
        }
        if (c == 'l') {
            i++;
            List<Object> l = new ArrayList<>();
            while (b[i] != 'e') l.add(value(depth + 1));
            i++;
            return l;
        }
        if (c == 'd') {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            while (b[i] != 'e') {
                if (!(value(depth + 1) instanceof byte[] k)) throw new IOException("bad bencode key");
                m.put(new String(k, StandardCharsets.ISO_8859_1), value(depth + 1));
            }
            i++;
            return m;
        }
        if (c >= '0' && c <= '9') {
            int colon = indexOf((byte) ':');
            int len = Integer.parseInt(new String(b, i, colon - i, StandardCharsets.ISO_8859_1));
            if (len < 0 || colon + 1 + len > b.length) throw new IOException("bad bencode string length");
            byte[] s = Arrays.copyOfRange(b, colon + 1, colon + 1 + len);
            i = colon + 1 + len;
            return s;
        }
        throw new IOException("bad bencode byte at " + i);
    }

    private int indexOf(byte x) throws IOException {
        for (int j = i; j < b.length; j++) if (b[j] == x) return j;
        throw new IOException("bad bencode: unterminated");
    }

    public static String str(Object o) {
        return o instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    public static long num(Object o, long def) {
        return o instanceof Long l ? l : def;
    }
}
