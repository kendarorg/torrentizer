package com.torrentizer.peer;

/** One length-prefixed peer wire message. id -1 is a keep-alive. */
public record Message(int id, byte[] payload) {
    public static final int CHOKE = 0, UNCHOKE = 1, INTERESTED = 2, NOT_INTERESTED = 3, HAVE = 4, BITFIELD = 5, REQUEST = 6,
            PIECE = 7, CANCEL = 8, SUGGEST = 13, HAVE_ALL = 14, HAVE_NONE = 15, REJECT = 16, ALLOWED_FAST = 17, EXTENDED = 20;
    public static final Message KEEP_ALIVE = new Message(-1, new byte[0]);

    /** Big-endian int at the offset of a payload, or -1 if it does not fit. */
    public static int intAt(byte[] p, int off) {
        if (off < 0 || p.length < off + 4) return -1;
        return ((p[off] & 0xff) << 24) | ((p[off + 1] & 0xff) << 16) | ((p[off + 2] & 0xff) << 8) | (p[off + 3] & 0xff);
    }

    public static byte[] ints(int... v) {
        byte[] b = new byte[v.length * 4];
        for (int i = 0; i < v.length; i++) {
            b[4 * i] = (byte) (v[i] >>> 24); b[4 * i + 1] = (byte) (v[i] >>> 16); b[4 * i + 2] = (byte) (v[i] >>> 8); b[4 * i + 3] = (byte) v[i];
        }
        return b;
    }

    /** Payload of request, cancel and reject: piece, offset, length. */
    public static byte[] block(int piece, int begin, int length) { return ints(piece, begin, length); }

    /** Payload of a piece message: piece, offset, then the data. */
    public static byte[] pieceData(int piece, int begin, byte[] data) {
        byte[] p = new byte[8 + data.length];
        System.arraycopy(ints(piece, begin), 0, p, 0, 8);
        System.arraycopy(data, 0, p, 8, data.length);
        return p;
    }
}
