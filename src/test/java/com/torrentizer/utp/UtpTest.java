package com.torrentizer.utp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class UtpTest {
    UtpMux server, client;
    BlockingQueue<UtpConnection> accepted = new LinkedBlockingQueue<>();

    @BeforeEach void setUp() throws Exception {
        server = new UtpMux(0);
        client = new UtpMux(0);
        server.setAcceptor(accepted::add);
    }

    @AfterEach void tearDown() {
        server.close();
        client.close();
    }

    InetSocketAddress serverAddr() { return new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()); }

    static byte[] data(int n) {
        byte[] b = new byte[n];
        new Random(42).nextBytes(b);
        return b;
    }

    /** Sends n bytes one way and checks they arrive intact and in order. */
    void transfer(UtpConnection from, UtpConnection to, int n) throws Exception {
        byte[] sent = data(n);
        Thread w = new Thread(() -> {
            try { from.out().write(sent); } catch (IOException e) { throw new RuntimeException(e); }
        });
        w.setDaemon(true);
        w.start();
        byte[] got = new byte[n];
        new DataInputStream(to.in()).readFully(got);
        w.join(10_000);
        assertArrayEquals(sent, got);
    }

    @Test void connectsAndTransfersBothWays() throws Exception {
        UtpConnection c = client.connect(serverAddr(), 3000);
        UtpConnection s = accepted.poll(3, TimeUnit.SECONDS);
        assertNotNull(s);
        c.setReadTimeout(10_000);
        s.setReadTimeout(10_000);
        transfer(c, s, 10);
        transfer(s, c, 5000);
        transfer(c, s, 3 << 20);
    }

    @Test void survivesPacketLoss() throws Exception {
        UtpConnection c = client.connect(serverAddr(), 3000);
        UtpConnection s = accepted.poll(3, TimeUnit.SECONDS);
        assertNotNull(s);
        client.setLossPercent(5);
        server.setLossPercent(5);
        c.setReadTimeout(20_000);
        s.setReadTimeout(20_000);
        transfer(c, s, 1 << 20);
        transfer(s, c, 256 << 10);
    }

    @Test void finGivesEndOfStreamAfterAllData() throws Exception {
        UtpConnection c = client.connect(serverAddr(), 3000);
        UtpConnection s = accepted.poll(3, TimeUnit.SECONDS);
        s.setReadTimeout(5000);
        byte[] d = data(50_000);
        c.out().write(d);
        c.close();
        byte[] got = s.in().readAllBytes();
        assertArrayEquals(d, got);
    }

    @Test void abortResetsThePeer() throws Exception {
        UtpConnection c = client.connect(serverAddr(), 3000);
        UtpConnection s = accepted.poll(3, TimeUnit.SECONDS);
        s.setReadTimeout(5000);
        c.abort();
        assertThrows(IOException.class, () -> s.in().read());
    }

    @Test void readTimesOut() throws Exception {
        UtpConnection c = client.connect(serverAddr(), 3000);
        c.setReadTimeout(200);
        assertThrows(SocketTimeoutException.class, () -> c.in().read());
    }

    @Test void connectToNobodyTimesOut() throws Exception {
        server.setAcceptor(null);
        long t = System.currentTimeMillis();
        assertThrows(SocketTimeoutException.class, () -> client.connect(serverAddr(), 800));
        assertTrue(System.currentTimeMillis() - t < 3000);
        assertEquals(0, client.connectionCount());
    }
}
