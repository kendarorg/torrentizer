package com.torrentizer.tracker;

import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UdpTrackerClientTest {
    static String h(int i) { return String.format("%040x", i); }

    @Test void reusesConnectionIdAcrossScrapeAndAnnounce() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[2048];
                try {
                    while (!server.isClosed()) {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        server.receive(p);
                        ByteBuffer in = ByteBuffer.wrap(buf, 0, p.getLength());
                        long conn = in.getLong();
                        int action = in.getInt(), tx = in.getInt();
                        ByteBuffer out;
                        if (action == 0) {
                            connects.incrementAndGet();
                            out = ByteBuffer.allocate(16).putInt(0).putInt(tx).putLong(0xCAFEL);
                        } else if (conn != 0xCAFEL) {
                            continue;
                        } else if (action == 2) {
                            int n = (p.getLength() - 16) / 20;
                            out = ByteBuffer.allocate(8 + 12 * n).putInt(2).putInt(tx);
                            for (int i = 0; i < n; i++) out.putInt(i + 1).putInt(0).putInt(7);
                        } else {
                            out = ByteBuffer.allocate(20 + 6).putInt(1).putInt(tx).putInt(1800).putInt(4).putInt(9)
                                    .put(new byte[]{10, 0, 0, 5}).putShort((short) 6881);
                        }
                        server.send(new DatagramPacket(out.array(), out.capacity(), p.getSocketAddress()));
                    }
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();
            try (UdpTrackerClient c = new UdpTrackerClient("127.0.0.1", server.getLocalPort(), Duration.ofSeconds(2))) {
                var sw = c.scrape(List.of(h(1), h(2)));
                assertEquals(1, sw.get(h(1)).seeders());
                assertEquals(2, sw.get(h(2)).seeders());
                assertEquals(7, sw.get(h(2)).leechers());
                var a = c.announce(h(1));
                assertEquals(9, a.seeders());
                assertEquals(1800, a.intervalSec());
                assertEquals(1, a.peers().size());
                assertEquals(6881, a.peers().get(0).getPort());
                c.announce(h(2));
                assertEquals(1, c.connects());
                assertEquals(1, connects.get());
            }
        }
    }

    @Test void bencodeParsesAnnounceAndScrapeShapes() throws Exception {
        byte[] hash = HexFormat.of().parseHex(h(0xab));
        byte[] body = ("d5:filesd20:" + new String(hash, java.nio.charset.StandardCharsets.ISO_8859_1) + "d8:completei3e10:incompletei2eeee")
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        var m = (java.util.Map<?, ?>) Bencode.decode(body);
        var files = (java.util.Map<?, ?>) m.get("files");
        assertEquals(1, files.size());
        assertThrows(java.io.IOException.class, () -> Bencode.decode("d3:foo".getBytes()));
    }
}
