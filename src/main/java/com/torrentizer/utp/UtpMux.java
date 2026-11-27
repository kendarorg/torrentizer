package com.torrentizer.utp;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * One UDP socket shared by all uTP connections (BEP 29): demultiplexes incoming datagrams by (remote address,
 * connection id), and runs the timer that drives retransmission. Connections are outbound; an acceptor for inbound
 * ones is optional (tests use it). One socket and one local port also keeps the NAT mapping stable, which hole
 * punching (BEP 55) relies on.
 */
public final class UtpMux implements Closeable {
    record Key(InetSocketAddress addr, int id) {}

    private final DatagramSocket socket;
    private final Map<Key, UtpConnection> conns = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private volatile Consumer<UtpConnection> acceptor;
    private volatile boolean closed;
    private volatile int lossPercent;

    /** @param port local UDP port, 0 for any */
    public UtpMux(int port) throws SocketException {
        socket = new DatagramSocket(port);
        try { socket.setReceiveBufferSize(1 << 20); socket.setSendBufferSize(1 << 20); } catch (SocketException ignored) { /* best effort */ }
        Thread rx = new Thread(this::receiveLoop, "utp-rx");
        Thread tick = new Thread(this::tickLoop, "utp-tick");
        rx.setDaemon(true);
        tick.setDaemon(true);
        rx.start();
        tick.start();
    }

    public int port() { return socket.getLocalPort(); }

    /** Receives inbound connections (SYN from unknown peers); without one they are ignored. */
    public void setAcceptor(Consumer<UtpConnection> acceptor) { this.acceptor = acceptor; }

    /** Test hook: drop this percentage of outgoing datagrams. */
    void setLossPercent(int p) { this.lossPercent = p; }

    public int connectionCount() { return conns.size(); }

    /** Opens a connection: sends SYNs until the peer answers or the timeout passes. */
    public UtpConnection connect(InetSocketAddress remote, int timeoutMs) throws IOException {
        if (closed) throw new IOException("uTP closed");
        UtpConnection c;
        int recv;
        do {
            recv = random.nextInt(0x10000);
            c = new UtpConnection(this, remote, recv, (recv + 1) & 0xffff, System.currentTimeMillis() + timeoutMs);
        } while (conns.putIfAbsent(new Key(remote, recv), c) != null);
        c.startConnect();
        try {
            c.awaitConnected();
        } catch (IOException | RuntimeException e) {
            c.abort();
            throw e;
        }
        return c;
    }

    void send(InetSocketAddress to, byte[] buf, int len) {
        if (closed) return;
        int loss = lossPercent;
        if (loss > 0 && random.nextInt(100) < loss) return;
        try {
            socket.send(new DatagramPacket(buf, len, to));
        } catch (IOException | RuntimeException ignored) { /* unreachable network: retransmission or the timeout deals with it */ }
    }

    void remove(UtpConnection c) {
        conns.remove(new Key(c.remote(), c.recvId()), c);
    }

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        while (!closed) {
            try {
                dp.setLength(buf.length);
                socket.receive(dp);
                int len = dp.getLength();
                if (len < UtpConnection.HEADER || (buf[0] & 0xf) != 1) continue;
                int type = (buf[0] >> 4) & 0xf;
                int id = ((buf[2] & 0xff) << 8) | (buf[3] & 0xff);
                InetSocketAddress src = (InetSocketAddress) dp.getSocketAddress();
                // a SYN carries the id the initiator receives on; the responder's own receive id is one more
                Key key = new Key(src, type == UtpConnection.ST_SYN ? (id + 1) & 0xffff : id);
                UtpConnection c = conns.get(key);
                long now = System.currentTimeMillis();
                if (c != null) {
                    c.onPacket(buf, len, now);
                } else if (type == UtpConnection.ST_SYN && acceptor != null) {
                    UtpConnection n = UtpConnection.accepted(this, src, id, ((buf[16] & 0xff) << 8) | (buf[17] & 0xff));
                    if (conns.putIfAbsent(key, n) == null) {
                        n.startAccepted();
                        acceptor.accept(n);
                    }
                }
            } catch (IOException e) {
                if (closed) return;
            } catch (RuntimeException e) {
                // a malformed datagram must not kill the receiver
            }
        }
    }

    private void tickLoop() {
        while (!closed) {
            try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            long now = System.currentTimeMillis();
            for (UtpConnection c : conns.values()) {
                try { c.tick(now); } catch (RuntimeException ignored) { /* keep the timer alive */ }
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        for (UtpConnection c : conns.values()) c.abort();
        socket.close();
    }
}
