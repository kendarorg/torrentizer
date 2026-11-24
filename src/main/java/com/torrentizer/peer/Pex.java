package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Peer exchange (BEP 11, ut_pex): decoding of the peers a connected peer tells us about, and the matching encoder. */
public final class Pex {
    public static final String NAME = "ut_pex";
    /** The extension id we announce for ut_pex in our extension handshake: peers send us PEX messages under this id. */
    public static final int OUR_ID = 2;
    /** More peers than this in one message are ignored (a well-behaved client sends far fewer). */
    public static final int MAX_PER_MESSAGE = 200;

    private Pex() {}

    /** The compact IPv4 ("added") and IPv6 ("added6") peers of a ut_pex message body (the bencoded dictionary). Never throws on bad entries. */
    public static List<InetSocketAddress> parse(byte[] body) throws IOException {
        List<InetSocketAddress> out = new ArrayList<>();
        if (!(Bencode.decode(body) instanceof Map<?, ?> m)) throw new IOException("bad ut_pex message");
        compact(m.get("added"), 4, out);
        compact(m.get("added6"), 16, out);
        return out;
    }

    private static void compact(Object v, int ipLen, List<InetSocketAddress> out) {
        if (!(v instanceof byte[] b)) return;
        int entry = ipLen + 2;
        for (int off = 0; off + entry <= b.length && out.size() < MAX_PER_MESSAGE; off += entry) {
            int port = ((b[off + ipLen] & 0xff) << 8) | (b[off + ipLen + 1] & 0xff);
            if (port == 0) continue;
            byte[] ip = new byte[ipLen];
            System.arraycopy(b, off, ip, 0, ipLen);
            try {
                InetAddress a = InetAddress.getByAddress(ip);
                if (a.isAnyLocalAddress() || a.isMulticastAddress()) continue;
                out.add(new InetSocketAddress(a, port));
            } catch (UnknownHostException ignored) { /* wrong length cannot happen here */ }
        }
    }

    /** A ut_pex message body announcing the given peers (all as "added"; used by tests and fake peers). */
    public static byte[] encode(Collection<InetSocketAddress> peers) {
        java.io.ByteArrayOutputStream v4 = new java.io.ByteArrayOutputStream(), v6 = new java.io.ByteArrayOutputStream();
        for (InetSocketAddress p : peers) {
            byte[] ip = p.getAddress().getAddress();
            var o = ip.length == 4 ? v4 : v6;
            o.writeBytes(ip);
            o.write(p.getPort() >>> 8);
            o.write(p.getPort());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("added", v4.toByteArray());
        if (v6.size() > 0) m.put("added6", v6.toByteArray());
        return Bencode.encode(m);
    }
}
