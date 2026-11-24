package com.torrentizer.tracker;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** BEP 15 client. The connection id is reused for its whole validity (about a minute) across scrapes and announces. */
public final class UdpTrackerClient implements TrackerClient {
    private static final long CONNECT_MAGIC = 0x41727101980L;
    private static final long CONNECTION_TTL_MS = 55_000;
    private static final int NUM_WANT = 50;

    private final String host;
    private final int port;
    private final int timeoutMs;
    private final Random random = new Random();
    private DatagramSocket socket;
    private long connectionId;
    private long connectionExpiry;
    private int connects;

    public UdpTrackerClient(String host, int port, Duration timeout) {
        this.host = host;
        this.port = port;
        this.timeoutMs = (int) Math.max(200, timeout.toMillis());
    }

    /** Number of connect handshakes performed so far (connection id reuse keeps this low). */
    public int connects() { return connects; }

    @Override
    public int maxScrapeBatch() { return 70; }

    @Override
    public Map<String, Swarm> scrape(List<String> hexHashes) throws IOException {
        Map<String, Swarm> out = new HashMap<>();
        for (int i = 0; i < hexHashes.size(); i += maxScrapeBatch()) {
            List<String> chunk = hexHashes.subList(i, Math.min(hexHashes.size(), i + maxScrapeBatch()));
            ByteBuffer r = call(2, 20 * chunk.size(), body -> {
                for (String h : chunk) body.put(HexFormat.of().parseHex(h));
            }, 8 + 12 * chunk.size());
            for (String h : chunk) {
                int seeders = r.getInt();
                r.getInt(); // completed
                out.put(h, new Swarm(seeders, r.getInt()));
            }
        }
        return out;
    }

    @Override
    public Announce announce(String hexHash) throws IOException {
        ByteBuffer r = call(1, 82, body -> {
            body.put(HexFormat.of().parseHex(hexHash)).put(PEER_ID);
            body.putLong(0).putLong(1L << 30).putLong(0); // downloaded, left (never complete), uploaded
            body.putInt(0).putInt(0).putInt(random.nextInt()).putInt(NUM_WANT).putShort((short) 6881);
        }, 20);
        int interval = r.getInt(), leechers = r.getInt(), seeders = r.getInt();
        int peerLen = socket.getInetAddress() instanceof Inet6Address ? 18 : 6;
        List<InetSocketAddress> peers = new ArrayList<>();
        while (r.remaining() >= peerLen) {
            byte[] ip = new byte[peerLen - 2];
            r.get(ip);
            int p = r.getShort() & 0xffff;
            if (p == 0) continue;
            try { peers.add(new InetSocketAddress(InetAddress.getByAddress(ip), p)); } catch (UnknownHostException ignored) {}
        }
        return new Announce(interval, 0, seeders, leechers, peers);
    }

    /** Sends one request and returns the response positioned after action and transaction id; retries once on loss. */
    private ByteBuffer call(int action, int bodyLen, Consumer<ByteBuffer> body, int minLen) throws IOException {
        IOException last = new IOException("tracker " + host + ":" + port + " did not answer");
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                ensureConnected();
                int tx = random.nextInt();
                ByteBuffer req = ByteBuffer.allocate(16 + bodyLen).putLong(connectionId).putInt(action).putInt(tx);
                body.accept(req);
                socket.send(new DatagramPacket(req.array(), req.capacity()));
                ByteBuffer r = receive(tx);
                int a = r.getInt();
                r.getInt();
                if (a == 3) throw new IOException("tracker error: " + new String(r.array(), 8, r.limit() - 8, StandardCharsets.UTF_8));
                if (a != action || r.limit() < minLen) throw new IOException("unexpected tracker response");
                return r;
            } catch (SocketTimeoutException e) {
                connectionExpiry = 0;
                last = e;
            }
        }
        throw last;
    }

    private ByteBuffer receive(int tx) throws IOException {
        byte[] buf = new byte[4096];
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (true) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0) throw new SocketTimeoutException();
            socket.setSoTimeout((int) left);
            socket.receive(p);
            if (p.getLength() < 8) continue;
            ByteBuffer r = ByteBuffer.wrap(Arrays.copyOf(buf, p.getLength()));
            if (r.getInt(4) != tx) continue; // stale reply of an earlier request
            return r;
        }
    }

    private void ensureConnected() throws IOException {
        if (socket == null) {
            InetSocketAddress addr = new InetSocketAddress(host, port);
            if (addr.isUnresolved()) throw new UnknownHostException(host);
            socket = new DatagramSocket();
            socket.connect(addr);
        }
        if (System.currentTimeMillis() < connectionExpiry) return;
        int tx = random.nextInt();
        socket.send(new DatagramPacket(ByteBuffer.allocate(16).putLong(CONNECT_MAGIC).putInt(0).putInt(tx).array(), 16));
        connects++;
        ByteBuffer r = receive(tx);
        int a = r.getInt();
        r.getInt();
        if (a != 0 || r.limit() < 16) throw new IOException("bad connect response");
        connectionId = r.getLong();
        connectionExpiry = System.currentTimeMillis() + CONNECTION_TTL_MS;
    }

    @Override
    public void close() {
        if (socket != null) socket.close();
        socket = null;
        connectionExpiry = 0;
    }
}
