package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;

import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** An in-process BitTorrent peer on a loopback port: handshake, BEP 10, BEP 9 metadata serving, bitfield / have-all. */
public final class FakePeer implements Closeable {
    public enum Mode { BITFIELD, HAVE_ALL, HAVE_NONE, SILENT }

    public final byte[] infoHash;
    public final byte[] metadata;
    public final int pieces;
    public volatile Mode mode = Mode.HAVE_ALL;
    /** For Mode.BITFIELD: the bitfield sent. */
    public volatile Bitfield bits;
    public volatile boolean corruptMetadata;
    /** Peers announced to the remote side with ut_pex (right after its extension handshake), if any. */
    public volatile List<InetSocketAddress> pexPeers = List.of();
    public final AtomicInteger connections = new AtomicInteger();
    public final AtomicInteger metadataRequests = new AtomicInteger();
    private final ServerSocket server;

    public FakePeer(byte[] infoHash, byte[] metadata, int pieces) throws IOException {
        this.infoHash = infoHash;
        this.metadata = metadata;
        this.pieces = pieces;
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::acceptLoop, "fake-peer-accept");
        t.setDaemon(true);
        t.start();
    }

    public InetSocketAddress address() { return new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()); }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                connections.incrementAndGet();
                Thread t = new Thread(() -> serve(s), "fake-peer");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket s) {
        try (s) {
            s.setSoTimeout(30_000);
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            byte[] hs = new byte[68];
            in.readFully(hs);
            byte[] reserved = new byte[8];
            reserved[5] = 0x10;
            if (mode == Mode.HAVE_ALL || mode == Mode.HAVE_NONE) reserved[7] = 0x04;
            byte[] reply = new byte[68];
            reply[0] = 19;
            System.arraycopy("BitTorrent protocol".getBytes(), 0, reply, 1, 19);
            System.arraycopy(reserved, 0, reply, 20, 8);
            System.arraycopy(infoHash, 0, reply, 28, 20);
            Arrays.fill(reply, 48, 68, (byte) 'x');
            out.write(reply);
            out.flush();
            Map<String, Object> ext = new LinkedHashMap<>();
            Map<String, Object> ids = new LinkedHashMap<>();
            if (metadata != null) ids.put("ut_metadata", 3);
            if (!pexPeers.isEmpty()) ids.put("ut_pex", 4);
            ext.put("m", ids);
            if (metadata != null) ext.put("metadata_size", metadata.length);
            sendExt(out, 0, Bencode.encode(ext));
            switch (mode) {
                case BITFIELD -> send(out, Message.BITFIELD, bits.toPayload());
                case HAVE_ALL -> send(out, Message.HAVE_ALL, new byte[0]);
                case HAVE_NONE -> send(out, Message.HAVE_NONE, new byte[0]);
                case SILENT -> { }
            }
            int remoteMeta = 0;
            while (true) {
                int len = in.readInt();
                if (len == 0) continue;
                int id = in.readUnsignedByte();
                byte[] payload = new byte[len - 1];
                in.readFully(payload);
                if (id != Message.EXTENDED || payload.length == 0) continue;
                byte[] body = Arrays.copyOfRange(payload, 1, payload.length);
                if (payload[0] == 0) {
                    Map<?, ?> m = (Map<?, ?>) Bencode.decode(body);
                    if (m.get("m") instanceof Map<?, ?> mm) {
                        remoteMeta = (int) Bencode.num(mm.get("ut_metadata"), 0);
                        int remotePex = (int) Bencode.num(mm.get("ut_pex"), 0);
                        if (remotePex > 0 && !pexPeers.isEmpty()) sendExt(out, remotePex, Pex.encode(pexPeers));
                    }
                } else if (payload[0] == 3 && metadata != null) {
                    Map<?, ?> m = (Map<?, ?>) Bencode.decode(body);
                    int piece = (int) Bencode.num(m.get("piece"), 0);
                    metadataRequests.incrementAndGet();
                    int off = piece * MetadataTransfer.PIECE;
                    byte[] chunk = Arrays.copyOfRange(metadata, off, Math.min(metadata.length, off + MetadataTransfer.PIECE));
                    if (corruptMetadata && chunk.length > 0) chunk[0] ^= 0x55;
                    sendExt(out, remoteMeta, MetadataTransfer.dataMessage(piece, metadata.length, chunk));
                }
            }
        } catch (IOException ignored) {
            // the prober hung up
        }
    }

    private static synchronized void send(DataOutputStream out, int id, byte[] payload) throws IOException {
        out.writeInt(1 + payload.length);
        out.write(id);
        out.write(payload);
        out.flush();
    }

    private static void sendExt(DataOutputStream out, int extId, byte[] body) throws IOException {
        byte[] p = new byte[body.length + 1];
        p[0] = (byte) extId;
        System.arraycopy(body, 0, p, 1, body.length);
        send(out, Message.EXTENDED, p);
    }

    /** A torrent with the given files: returns {info bytes, 40 hex hash as bytes}. Pieces are 16 KiB. */
    public static byte[] info(String name, List<TorrentInfo.FileEntry> files) {
        long total = files.stream().mapToLong(TorrentInfo.FileEntry::length).sum();
        int pieces = (int) ((total + 16383) / 16384);
        return TorrentInfo.build(name, 16384, files, new byte[pieces * 20]);
    }

    @Override
    public void close() {
        try { server.close(); } catch (IOException ignored) {}
    }
}
