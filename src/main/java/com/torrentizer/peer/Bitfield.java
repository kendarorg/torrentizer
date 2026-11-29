package com.torrentizer.peer;

/** Which pieces a peer has. Wire order: the high bit of byte 0 is piece 0. */
public final class Bitfield {
    private final byte[] bits;

    private Bitfield(byte[] bits) { this.bits = bits; }

    public static Bitfield ofPayload(byte[] payload) { return new Bitfield(payload.clone()); }

    /** Empty bitfield sized for the given number of pieces. */
    public static Bitfield empty(int pieces) { return new Bitfield(new byte[(pieces + 7) / 8]); }

    public static Bitfield full(int pieces) {
        Bitfield b = empty(pieces);
        for (int i = 0; i < pieces; i++) b.set(i);
        return b;
    }

    public synchronized void set(int piece) {
        int i = piece >> 3;
        if (piece < 0 || i >= bits.length) return;
        bits[i] |= (byte) (0x80 >> (piece & 7));
    }

    public synchronized boolean has(int piece) {
        int i = piece >> 3;
        return piece >= 0 && i < bits.length && (bits[i] & (0x80 >> (piece & 7))) != 0;
    }

    /** True if every one of the first {@code pieces} pieces is present and the payload is not shorter than needed. */
    public synchronized boolean complete(int pieces) {
        if (pieces <= 0 || bits.length < (pieces + 7) / 8) return false;
        for (int i = 0; i < pieces; i++) if ((bits[i >> 3] & (0x80 >> (i & 7))) == 0) return false;
        return true;
    }

    public synchronized int count(int pieces) {
        int n = 0;
        for (int i = 0; i < pieces && (i >> 3) < bits.length; i++) if ((bits[i >> 3] & (0x80 >> (i & 7))) != 0) n++;
        return n;
    }

    public synchronized byte[] toPayload() { return bits.clone(); }

    public synchronized Bitfield copy() { return new Bitfield(bits.clone()); }
}
