package com.torrentizer.peer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * An outbound TCP connection to one peer, after the BitTorrent handshake. Shared by the probe engine and (later) the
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

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final byte[] remoteReserved;
    private final byte[] remotePeerId;
    private final InetSocketAddress address;

    private PeerConnection(Socket socket, InetSocketAddress address, byte[] reserved, byte[] peerId) throws IOException {
        this.socket = socket;
        this.address = address;
        this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 8192));
        this.out = new BufferedOutputStream(socket.getOutputStream(), 8192);
        this.remoteReserved = reserved;
        this.remotePeerId = peerId;
    }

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
     * Connects and handshakes. A failed attempt is reset, not lingered.
     * @throws HandshakeException if connected but the handshake failed; other IOException if the TCP connect failed.
     */
    public static PeerConnection open(InetSocketAddress address, byte[] infoHash, byte[] peerId, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.connect(address, connectTimeoutMs);
        } catch (IOException | RuntimeException e) {
            reset(s);
            throw e;
        }
        try {
            s.setSoTimeout(readTimeoutMs);
            byte[] hs = new byte[68];
            hs[0] = 19;
            System.arraycopy(PROTOCOL, 0, hs, 1, 19);
            hs[25] = 0x10;  // reserved byte 5, bit 0x10: extension protocol (BEP 10)
            hs[27] = 0x04;  // reserved byte 7, bit 0x04: fast extension (BEP 6)
            System.arraycopy(infoHash, 0, hs, 28, 20);
            System.arraycopy(peerId, 0, hs, 48, 20);
            OutputStream o = s.getOutputStream();
            o.write(hs);
            o.flush();
            DataInputStream i = new DataInputStream(s.getInputStream());
            byte[] r = new byte[68];
            i.readFully(r);
            if (r[0] != 19 || !Arrays.equals(Arrays.copyOfRange(r, 1, 20), PROTOCOL)) throw new IOException("not a BitTorrent peer");
            if (!Arrays.equals(Arrays.copyOfRange(r, 28, 48), infoHash)) throw new IOException("peer answered for another info hash");
            return new PeerConnection(s, address, Arrays.copyOfRange(r, 20, 28), Arrays.copyOfRange(r, 48, 68));
        } catch (IOException e) {
            reset(s);
            throw new HandshakeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        } catch (RuntimeException e) {
            reset(s);
            throw e;
        }
    }

    public InetSocketAddress address() { return address; }

    public byte[] remotePeerId() { return remotePeerId.clone(); }

    public boolean supportsExtensions() { return (remoteReserved[5] & 0x10) != 0; }

    public boolean supportsFast() { return (remoteReserved[7] & 0x04) != 0; }

    public void setReadTimeout(int ms) throws IOException { socket.setSoTimeout(Math.max(1, ms)); }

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
        try { socket.close(); } catch (IOException ignored) {}
    }

    /** Hard close: linger 0 makes the OS send RST and keep no TIME_WAIT socket. For probes. */
    public void abort() { reset(socket); }

    private static void reset(Socket s) {
        try { s.setSoLinger(true, 0); } catch (IOException ignored) {}
        try { s.close(); } catch (IOException ignored) {}
    }
}
