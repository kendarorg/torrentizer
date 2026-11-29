package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;
import com.torrentizer.peer.Message;
import com.torrentizer.peer.Pex;
import com.torrentizer.tracker.Bencode;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** An in-process peer that serves the pieces of a {@link TestTorrent} it has: bitfield, unchoke on interest, piece data. */
final class FakeSeeder implements Closeable {
    private final TestTorrent torrent;
    private final Bitfield has;
    private final ServerSocket server;
    /** Send damaged data for every block. */
    volatile boolean corrupt;
    /** Peers announced with ut_pex once the downloader says it understands it (this makes the seeder advertise BEP 10). */
    volatile List<InetSocketAddress> pex = List.of();
    final AtomicInteger connections = new AtomicInteger(), requests = new AtomicInteger();

    FakeSeeder(TestTorrent torrent, Bitfield has) throws IOException {
        this.torrent = torrent;
        this.has = has;
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::acceptLoop, "fake-seeder-accept");
        t.setDaemon(true);
        t.start();
    }

    static FakeSeeder complete(TestTorrent t) throws IOException { return new FakeSeeder(t, Bitfield.full(t.pieces())); }

    InetSocketAddress address() { return new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()); }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                connections.incrementAndGet();
                Thread t = new Thread(() -> serve(s), "fake-seeder");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    /** Reads the 68 byte handshake and answers it (no extensions). */
    static void handshake(Socket s, byte[] infoHash) throws IOException {
        handshake(s, infoHash, false);
    }

    static void handshake(Socket s, byte[] infoHash, boolean extensions) throws IOException {
        new DataInputStream(s.getInputStream()).readFully(new byte[68]);
        byte[] reply = new byte[68];
        reply[0] = 19;
        System.arraycopy("BitTorrent protocol".getBytes(), 0, reply, 1, 19);
        if (extensions) reply[25] = 0x10;
        System.arraycopy(infoHash, 0, reply, 28, 20);
        Arrays.fill(reply, 48, 68, (byte) 's');
        s.getOutputStream().write(reply);
        s.getOutputStream().flush();
    }

    static void send(DataOutputStream out, int id, byte[] payload) throws IOException {
        synchronized (out) {
            out.writeInt(1 + payload.length);
            out.write(id);
            out.write(payload);
            out.flush();
        }
    }

    private void serve(Socket s) {
        try (s) {
            s.setSoTimeout(30_000);
            handshake(s, torrent.infoHash(), !pex.isEmpty());
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            send(out, Message.BITFIELD, has.toPayload());
            while (true) {
                int len = in.readInt();
                if (len == 0) continue;
                int id = in.readUnsignedByte();
                byte[] payload = new byte[len - 1];
                in.readFully(payload);
                if (id == Message.EXTENDED && payload.length > 1 && payload[0] == 0 && !pex.isEmpty()) {
                    if (Bencode.decode(Arrays.copyOfRange(payload, 1, payload.length)) instanceof java.util.Map<?, ?> m
                            && m.get("m") instanceof java.util.Map<?, ?> mm && Bencode.num(mm.get(Pex.NAME), 0) > 0) {
                        byte[] body = Pex.encode(pex);
                        byte[] ext = new byte[body.length + 1];
                        ext[0] = (byte) Bencode.num(mm.get(Pex.NAME), 0);
                        System.arraycopy(body, 0, ext, 1, body.length);
                        send(out, Message.EXTENDED, ext);
                    }
                } else if (id == Message.INTERESTED) send(out, Message.UNCHOKE, new byte[0]);
                else if (id == Message.REQUEST) {
                    int piece = Message.intAt(payload, 0), begin = Message.intAt(payload, 4), n = Message.intAt(payload, 8);
                    requests.incrementAndGet();
                    if (!has.has(piece)) continue;
                    byte[] data = Arrays.copyOfRange(torrent.piece(piece), begin, begin + n);
                    if (corrupt && data.length > 0) data[0] ^= 0x55;
                    send(out, Message.PIECE, Message.pieceData(piece, begin, data));
                }
            }
        } catch (IOException ignored) {
            // the downloader hung up
        }
    }

    @Override
    public void close() {
        try { server.close(); } catch (IOException ignored) {}
    }
}
