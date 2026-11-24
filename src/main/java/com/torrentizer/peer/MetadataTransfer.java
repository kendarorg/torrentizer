package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Client side of BEP 9 (ut_metadata): requests the info dictionary in 16 KiB pieces and reassembles it. */
public final class MetadataTransfer {
    public static final int PIECE = 16384;
    private static final int REQUEST = 0, DATA = 1, REJECT = 2;

    private final int size;
    private final byte[] buf;
    private final boolean[] got;
    private int received;

    public MetadataTransfer(int size) {
        if (size <= 0 || size > TorrentInfo.MAX_METADATA) throw new IllegalArgumentException("bad metadata size " + size);
        this.size = size;
        this.buf = new byte[size];
        this.got = new boolean[pieces()];
    }

    public int pieces() { return (size + PIECE - 1) / PIECE; }

    public static byte[] request(int piece) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("msg_type", REQUEST);
        m.put("piece", piece);
        return Bencode.encode(m);
    }

    /** Builds a data message (used by tests and, later, by uploading metadata). */
    public static byte[] dataMessage(int piece, int totalSize, byte[] data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("msg_type", DATA);
        m.put("piece", piece);
        m.put("total_size", totalSize);
        byte[] head = Bencode.encode(m);
        byte[] out = new byte[head.length + data.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(data, 0, out, head.length, data.length);
        return out;
    }

    /** Feeds one ut_metadata payload (the bytes after the extension id). Returns true once every piece has arrived. */
    public boolean onMessage(byte[] payload) throws IOException {
        Bencode.Prefix p = Bencode.decodePrefix(payload);
        if (!(p.value() instanceof Map<?, ?> m)) throw new IOException("bad ut_metadata message");
        long type = Bencode.num(m.get("msg_type"), -1);
        if (type == REJECT) throw new IOException("peer rejected the metadata request");
        if (type != DATA) return complete(); // a request from the peer: nothing to serve
        long piece = Bencode.num(m.get("piece"), -1);
        if (piece < 0 || piece >= got.length) throw new IOException("bad metadata piece " + piece);
        int offset = (int) piece * PIECE;
        int len = payload.length - p.end();
        int expected = Math.min(PIECE, size - offset);
        if (len != expected) throw new IOException("metadata piece " + piece + " has " + len + " bytes, expected " + expected);
        if (!got[(int) piece]) {
            System.arraycopy(payload, p.end(), buf, offset, len);
            got[(int) piece] = true;
            received++;
        }
        return complete();
    }

    public boolean complete() { return received == got.length; }

    public byte[] bytes() { return buf; }
}
