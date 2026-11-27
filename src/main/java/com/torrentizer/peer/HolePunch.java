package com.torrentizer.peer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/**
 * Hole punching (BEP 55, ut_holepunch): a connected relay peer introduces two peers that cannot reach each other
 * directly. We send it a rendezvous naming the target; it sends both sides a connect message, and both dial each other
 * over uTP at once so that each NAT has an outgoing mapping when the other's packets arrive.
 * Wire format: type (1), address type (1: 0 = IPv4, 1 = IPv6), address (4 or 16), port (2), error code (4).
 */
public final class HolePunch {
    public static final String NAME = "ut_holepunch";
    /** The extension id we announce for ut_holepunch in our extension handshake. */
    public static final int OUR_ID = 3;
    public static final int RENDEZVOUS = 0, CONNECT = 1, ERROR = 2;
    public static final int ERR_NO_SUCH_PEER = 1, ERR_NOT_CONNECTED = 2, ERR_NO_SUPPORT = 3, ERR_NO_SELF = 4;

    public record Msg(int type, InetSocketAddress addr, int error) {}

    private HolePunch() {}

    public static byte[] encode(int type, InetSocketAddress addr, int error) {
        byte[] ip = addr.getAddress().getAddress();
        byte[] b = new byte[2 + ip.length + 2 + 4];
        b[0] = (byte) type;
        b[1] = (byte) (ip.length == 4 ? 0 : 1);
        System.arraycopy(ip, 0, b, 2, ip.length);
        int o = 2 + ip.length;
        b[o] = (byte) (addr.getPort() >>> 8);
        b[o + 1] = (byte) addr.getPort();
        b[o + 2] = (byte) (error >>> 24); b[o + 3] = (byte) (error >>> 16); b[o + 4] = (byte) (error >>> 8); b[o + 5] = (byte) error;
        return b;
    }

    public static Msg parse(byte[] b) throws IOException {
        if (b.length < 2) throw new IOException("short ut_holepunch message");
        int type = b[0] & 0xff;
        int ipLen = switch (b[1] & 0xff) { case 0 -> 4; case 1 -> 16; default -> throw new IOException("bad ut_holepunch address type"); };
        if (type > ERROR || b.length < 2 + ipLen + 2 + 4) throw new IOException("bad ut_holepunch message");
        byte[] ip = new byte[ipLen];
        System.arraycopy(b, 2, ip, 0, ipLen);
        int o = 2 + ipLen;
        int port = ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff);
        int err = Message.intAt(b, o + 2);
        if (port == 0) throw new IOException("bad ut_holepunch port");
        try {
            return new Msg(type, new InetSocketAddress(InetAddress.getByAddress(ip), port), err);
        } catch (UnknownHostException e) {
            throw new IOException("bad ut_holepunch address");
        }
    }
}
