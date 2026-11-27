package com.torrentizer.peer;

import com.torrentizer.utp.UtpConnection;
import com.torrentizer.utp.UtpMux;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class PeerConnectionUtpTest {
    UtpMux peerMux, ourMux;

    @AfterEach void tearDown() {
        PeerConnection.useUtp(null);
        if (peerMux != null) peerMux.close();
        if (ourMux != null) ourMux.close();
    }

    /** A peer reachable over uTP only: our TCP attempt to the same port is refused, uTP answers the handshake. */
    @Test void reachesAUtpOnlyPeerAndExchangesMessages() throws Exception {
        byte[] hash = new byte[20];
        Arrays.fill(hash, (byte) 7);
        peerMux = new UtpMux(0);
        peerMux.setAcceptor(c -> Thread.startVirtualThread(() -> {
            try {
                DataInputStream in = new DataInputStream(c.in());
                byte[] hs = new byte[68];
                in.readFully(hs);
                byte[] reply = hs.clone();
                reply[25] = 0x10;
                System.arraycopy(new byte[]{9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9}, 0, reply, 48, 20);
                c.out().write(reply);
                // one keep-alive-framed message: have 5
                c.out().write(new byte[]{0, 0, 0, 5, 4, 0, 0, 0, 5});
                c.out().flush();
                in.readInt();   // wait for the client to close
            } catch (Exception ignored) { /* test ends */ }
        }));
        ourMux = new UtpMux(0);
        PeerConnection.useUtp(ourMux);
        InetSocketAddress addr = new InetSocketAddress(InetAddress.getLoopbackAddress(), peerMux.port());
        try (PeerConnection conn = PeerConnection.open(addr, hash, PeerConnection.newPeerId(), 2000, 3000)) {
            assertTrue(conn.isUtp());
            assertTrue(conn.supportsExtensions());
            Message m = conn.read();
            assertEquals(Message.HAVE, m.id());
            assertEquals(5, Message.intAt(m.payload(), 0));
        }
    }

    @Test void tcpStillWinsWhenAvailable() throws Exception {
        ourMux = new UtpMux(0);
        PeerConnection.useUtp(ourMux);
        byte[] hash = new byte[20];
        try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread t = Thread.startVirtualThread(() -> {
                try (var s = ss.accept()) {
                    byte[] hs = s.getInputStream().readNBytes(68);
                    s.getOutputStream().write(hs);
                    s.getInputStream().read();
                } catch (Exception ignored) { /* test ends */ }
            });
            try (PeerConnection conn = PeerConnection.open(new InetSocketAddress(InetAddress.getLoopbackAddress(), ss.getLocalPort()), hash, PeerConnection.newPeerId(), 2000, 3000)) {
                assertFalse(conn.isUtp());
            }
            t.join(2000);
        }
    }

    @Test void deadPeerFailsWithAnIoException() throws Exception {
        ourMux = new UtpMux(0);
        PeerConnection.useUtp(ourMux);
        int closedPort;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { closedPort = ss.getLocalPort(); }
        long t = System.currentTimeMillis();
        assertThrows(java.io.IOException.class, () -> PeerConnection.open(new InetSocketAddress(InetAddress.getLoopbackAddress(), closedPort), new byte[20], PeerConnection.newPeerId(), 800, 1000));
        assertTrue(System.currentTimeMillis() - t < 4000);
    }
}
