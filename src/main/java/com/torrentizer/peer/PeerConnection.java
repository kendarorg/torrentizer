package com.torrentizer.peer;

import com.torrentizer.utp.UtpConnection;
import com.torrentizer.utp.UtpMux;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An outbound connection (TCP, or uTP when enabled with {@link #useUtp}) to one peer, after the BitTorrent handshake. Shared by the probe engine and (later) the
 * download engine: framing, handshake and the extension protocol live here, policy does not. Reads are for one thread;
 * writes are serialized.
 */
public final class PeerConnection implements Closeable {
    /** Largest message accepted (a bitfield of a very large torrent, or a block with headers, fits easily). */
    public static final int MAX_MESSAGE = 4 << 20;
    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.ISO_8859_1);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The TCP connection was made but the peer did not complete a valid handshake. */
    public static final class HandshakeException extends IOException {
        public HandshakeException(String message, Throwable cause) { super(message, cause); }
    }

    /** What the connection runs over: a TCP socket or a uTP connection. */
    private interface Link {
        InputStream in() throws IOException;
        OutputStream out() throws IOException;
        void readTimeout(int ms) throws IOException;
        /** Graceful close. */
        void close();
        /** Hard close (RST). */
        void abort();
        boolean utp();
    }

    private record TcpLink(Socket s) implements Link {
        public InputStream in() throws IOException { return s.getInputStream(); }
        public OutputStream out() throws IOException { return s.getOutputStream(); }
        public void readTimeout(int ms) throws IOException { s.setSoTimeout(Math.max(1, ms)); }
        public void close() { try { s.close(); } catch (IOException ignored) {} }
        public void abort() { reset(s); }
        public boolean utp() { return false; }
    }

    private record UtpLink(UtpConnection c) implements Link {
        public InputStream in() { return c.in(); }
        public OutputStream out() { return c.out(); }
        public void readTimeout(int ms) { c.setReadTimeout(ms); }
        public void close() { c.close(); }
        public void abort() { c.abort(); }
        public boolean utp() { return true; }
    }

    /** How long TCP gets alone before a uTP attempt starts in parallel (a TCP failure starts it at once). */
    private static final int UTP_DELAY_MS = 300;
    private static final ExecutorService DIAL = Executors.newVirtualThreadPerTaskExecutor();
    private static volatile UtpMux utpMux;

    private final Link link;
    private final DataInputStream in;
    private final OutputStream out;
    private final byte[] remoteReserved;
    private final byte[] remotePeerId;
    private final InetSocketAddress address;

    private PeerConnection(Link link, InetSocketAddress address, byte[] reserved, byte[] peerId) throws IOException {
        this.link = link;
        this.address = address;
        this.in = new DataInputStream(new BufferedInputStream(link.in(), 8192));
        this.out = new BufferedOutputStream(link.out(), 8192);
        this.remoteReserved = reserved;
        this.remotePeerId = peerId;
    }

    /** Enables uTP for every later {@link #open} (null disables it): connections then race TCP against uTP. */
    public static void useUtp(UtpMux mux) { utpMux = mux; }

    public static boolean utpEnabled() { return utpMux != null; }

    /** A fresh peer id: client tag plus random bytes. */
    public static byte[] newPeerId() {
        byte[] id = new byte[20];
        byte[] tag = "-TZ0300-".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(tag, 0, id, 0, tag.length);
        byte[] rnd = new byte[12];
        RANDOM.nextBytes(rnd);
        System.arraycopy(rnd, 0, id, tag.length, rnd.length);
        return id;
    }

    /**
     * Connects and handshakes. A failed attempt is reset, not lingered. With uTP enabled, TCP is tried first and uTP
     * joins after a short delay (or at once when TCP fails); the first connection that handshakes wins.
     * @throws HandshakeException if connected but the handshake failed; other IOException if the connect failed.
     */
    public static PeerConnection open(InetSocketAddress address, byte[] infoHash, byte[] peerId, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        UtpMux mux = utpMux;
        if (mux == null) return openTcp(address, infoHash, peerId, connectTimeoutMs, readTimeoutMs);
        CompletableFuture<PeerConnection> result = new CompletableFuture<>();
        AtomicInteger pending = new AtomicInteger(2);
        AtomicReference<IOException> error = new AtomicReference<>();
        CountDownLatch tcpDone = new CountDownLatch(1);
        DIAL.execute(() -> {
            try {
                PeerConnection c = openTcp(address, infoHash, peerId, connectTimeoutMs, readTimeoutMs);
                if (!result.complete(c)) c.abort();
            } catch (HandshakeException e) {
                result.completeExceptionally(e);   // a live host that does not speak BitTorrent: uTP will not help
            } catch (IOException | RuntimeException e) {
                attemptFailed(e, error, pending, result);
            } finally {
                tcpDone.countDown();
            }
        });
        DIAL.execute(() -> {
            try {
                tcpDone.await(UTP_DELAY_MS, TimeUnit.MILLISECONDS);
                if (result.isDone()) return;
                PeerConnection c = openUtp(mux, address, infoHash, peerId, connectTimeoutMs, readTimeoutMs);
                if (!result.complete(c)) c.abort();
            } catch (InterruptedException e) {
                // shutting down
            } catch (IOException | RuntimeException e) {
                attemptFailed(e, error, pending, result);
            }
        });
        try {
            return result.get();
        } catch (InterruptedException e) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while connecting");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException(e.getCause());
        }
    }

    private static void attemptFailed(Exception e, AtomicReference<IOException> error, AtomicInteger pending, CompletableFuture<PeerConnection> result) {
        IOException io = e instanceof IOException i ? i : new IOException(e);
        // the TCP error is the one reported (it is the first to fail, or the more telling one)
        error.compareAndSet(null, io);
        if (pending.decrementAndGet() == 0) result.completeExceptionally(error.get());
    }

    /** Connects over uTP only (for hole punching, where the peer is known to be behind a NAT). */
    public static PeerConnection openUtp(InetSocketAddress address, byte[] infoHash, byte[] peerId, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        UtpMux mux = utpMux;
        if (mux == null) throw new IOException("uTP is not enabled");
        return openUtp(mux, address, infoHash, peerId, connectTimeoutMs, readTimeoutMs);
    }

    private static PeerConnection openUtp(UtpMux mux, InetSocketAddress address, byte[] infoHash, byte[] peerId, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        UtpConnection c = mux.connect(address, connectTimeoutMs);
        return handshake(new UtpLink(c), address, infoHash, peerId, readTimeoutMs);
    }

    private static PeerConnection openTcp(InetSocketAddress address, byte[] infoHash, byte[] peerId, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.connect(address, connectTimeoutMs);
        } catch (IOException | RuntimeException e) {
            reset(s);
            throw e;
        }
        return handshake(new TcpLink(s), address, infoHash, peerId, readTimeoutMs);
    }

    private static PeerConnection handshake(Link l, InetSocketAddress address, byte[] infoHash, byte[] peerId, int readTimeoutMs) throws IOException {
        try {
            l.readTimeout(readTimeoutMs);
            byte[] hs = new byte[68];
            hs[0] = 19;
            System.arraycopy(PROTOCOL, 0, hs, 1, 19);
            hs[25] = 0x10;  // reserved byte 5, bit 0x10: extension protocol (BEP 10)
            hs[27] = 0x04;  // reserved byte 7, bit 0x04: fast extension (BEP 6)
            System.arraycopy(infoHash, 0, hs, 28, 20);
            System.arraycopy(peerId, 0, hs, 48, 20);
            OutputStream o = l.out();
            o.write(hs);
            o.flush();
            DataInputStream i = new DataInputStream(l.in());
            byte[] r = new byte[68];
            i.readFully(r);
            if (r[0] != 19 || !Arrays.equals(Arrays.copyOfRange(r, 1, 20), PROTOCOL)) throw new IOException("not a BitTorrent peer");
            if (!Arrays.equals(Arrays.copyOfRange(r, 28, 48), infoHash)) throw new IOException("peer answered for another info hash");
            return new PeerConnection(l, address, Arrays.copyOfRange(r, 20, 28), Arrays.copyOfRange(r, 48, 68));
        } catch (IOException e) {
            l.abort();
            throw new HandshakeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        } catch (RuntimeException e) {
            l.abort();
            throw e;
        }
    }

    public InetSocketAddress address() { return address; }

    public byte[] remotePeerId() { return remotePeerId.clone(); }

    public boolean supportsExtensions() { return (remoteReserved[5] & 0x10) != 0; }

    public boolean supportsFast() { return (remoteReserved[7] & 0x04) != 0; }

    /** True when this connection runs over uTP (the only kind a hole punch relay can usefully be). */
    public boolean isUtp() { return link.utp(); }

    public void setReadTimeout(int ms) throws IOException { link.readTimeout(ms); }

    public synchronized void send(int id, byte[] payload) throws IOException {
        int len = 1 + payload.length;
        out.write(new byte[]{(byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len});
        out.write(id);
        out.write(payload);
        out.flush();
    }

    public synchronized void sendKeepAlive() throws IOException {
        out.write(new byte[4]);
        out.flush();
    }

    /** Extended message (id 20): extId 0 is the extension handshake. */
    public void sendExtended(int extId, byte[] payload) throws IOException {
        byte[] p = new byte[payload.length + 1];
        p[0] = (byte) extId;
        System.arraycopy(payload, 0, p, 1, payload.length);
        send(Message.EXTENDED, p);
    }

    /** Blocks up to the read timeout; throws SocketTimeoutException, EOFException or IOException (oversized message). */
    public Message read() throws IOException {
        int len = in.readInt();
        if (len == 0) return Message.KEEP_ALIVE;
        if (len < 0 || len > MAX_MESSAGE) throw new IOException("message too large: " + len);
        int id = in.readUnsignedByte();
        byte[] payload = new byte[len - 1];
        in.readFully(payload);
        return new Message(id, payload);
    }

    /** Graceful close (FIN): for connections that did real work. */
    @Override
    public void close() {
        link.close();
    }

    /** Hard close: TCP linger 0 makes the OS send RST and keep no TIME_WAIT socket; uTP sends a RESET. For probes. */
    public void abort() { link.abort(); }

    private static void reset(Socket s) {
        try { s.setSoLinger(true, 0); } catch (IOException ignored) {}
        try { s.close(); } catch (IOException ignored) {}
    }
}
