package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;
import com.torrentizer.peer.Message;
import com.torrentizer.probe.ConnectionBudget;
import com.torrentizer.storage.Db;
import com.torrentizer.storage.Store;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class DownloadTest {
    @TempDir java.nio.file.Path dir;

    private static final class Mem implements ProgressStore {
        final Map<String, byte[]> saved = new ConcurrentHashMap<>();
        @Override public void save(String hash, byte[] bits) { saved.put(hash, bits.clone()); }
        @Override public byte[] load(String hash) { return saved.get(hash); }
        @Override public void delete(String hash) { saved.remove(hash); }
    }

    private static final class Events implements DownloadListener {
        final List<String> bans = new CopyOnWriteArrayList<>();
        final AtomicInteger pieces = new AtomicInteger();
        volatile boolean complete;
        @Override public void onPiece(String hash, int verified, int total) { pieces.incrementAndGet(); }
        @Override public void onComplete(String hash) { complete = true; }
        @Override public void onBan(String hash, String peer) { bans.add(peer); }
    }

    private Download download(TestTorrent t, Mem progress, Events ev) {
        return download(t, progress, ev, DownloadSettings.defaults());
    }

    private Download download(TestTorrent t, Mem progress, Events ev, DownloadSettings s) {
        return new Download(t.hash(), t.info(), dir, () -> s, progress, ev, new RateLimiter(0), new RateLimiter(0),
                new byte[20], System::currentTimeMillis, new Random(5));
    }

    /** Plays the engine: dispatches and ticks until the condition holds. */
    private static void drive(Download d, BooleanSupplier until) throws InterruptedException {
        ConnectionBudget budget = new ConnectionBudget();
        long end = System.currentTimeMillis() + 20_000;
        while (!until.getAsBoolean() && System.currentTimeMillis() < end) {
            d.dispatch(budget, 100);
            d.tick();
            Thread.sleep(20);
        }
        assertTrue(until.getAsBoolean(), "timed out; progress " + d.progress());
    }

    @Test void downloadsAMultiFileTorrentFromASeederIntoTheTargetFiles() throws Exception {
        TestTorrent t = TestTorrent.of("album", 32768, 100_000, 0, 33_333, 70_000);
        Mem mem = new Mem();
        Events ev = new Events();
        try (FakeSeeder seeder = FakeSeeder.complete(t); Download d = download(t, mem, ev)) {
            d.resume();
            d.addPeers(List.of(seeder.address()));
            drive(d, () -> d.state() == Download.State.COMPLETE);
            assertEquals(t.pieces(), d.picker().haveCount());
            assertTrue(ev.complete);
            assertEquals(t.pieces(), ev.pieces.get());
            assertTrue(t.writtenTo(dir));
            assertEquals(0, java.nio.file.Files.size(dir.resolve("album/d/f1.bin")));
            Download.Progress p = d.progress();
            assertEquals(t.content().length, p.verifiedBytes());
            assertEquals(t.content().length, p.downloaded());
            assertTrue(Bitfield.ofPayload(mem.load(t.hash())).complete(t.pieces()), "final progress is persisted");
        }
    }

    @Test void peersThatKeepSendingBadDataAreBannedAndTheDownloadStillCompletes() throws Exception {
        TestTorrent t = TestTorrent.of("bad", 16384, 24 * 16384L + 100);
        Events ev = new Events();
        try (FakeSeeder bad = FakeSeeder.complete(t); FakeSeeder good = FakeSeeder.complete(t); Download d = download(t, new Mem(), ev)) {
            bad.corrupt = true;
            d.resume();
            d.addPeers(List.of(bad.address(), good.address()));
            drive(d, () -> d.state() == Download.State.COMPLETE);
            String badKey = bad.address().getHostString() + ":" + bad.address().getPort();
            assertEquals(List.of(badKey), ev.bans);
            assertEquals(Set.of(badKey), d.banned());
            assertTrue(t.writtenTo(dir), "no damaged block reached the files");
            // a banned peer is not taken again
            int before = bad.connections.get();
            assertEquals(0, d.addPeers(List.of(bad.address())));
            d.dispatch(new ConnectionBudget(), 10);
            Thread.sleep(100);
            assertEquals(before, bad.connections.get());
        }
    }

    @Test void badPiecesBelowTheBanThresholdAreFetchedAgain() throws Exception {
        TestTorrent t = TestTorrent.of("flaky", 16384, 4 * 16384L);
        DownloadSettings lenient = DownloadSettings.fromMap(Map.of("downloadBanThreshold", "1000000"));
        try (FakeSeeder seeder = FakeSeeder.complete(t); Download d = download(t, new Mem(), new Events(), lenient)) {
            seeder.corrupt = true;
            d.resume();
            d.addPeers(List.of(seeder.address()));
            drive(d, () -> seeder.requests.get() >= 2);
            assertEquals(0, d.picker().haveCount());
            assertTrue(d.banned().isEmpty(), "below the ban threshold " + d.banned());
            seeder.corrupt = false;
            drive(d, () -> d.state() == Download.State.COMPLETE);
            assertTrue(t.writtenTo(dir));
        }
    }

    @Test void resumeSkipsPersistedPiecesAndReverifiesThemOnDisk() throws Exception {
        TestTorrent t = TestTorrent.of("resume", 16384, 20 * 16384L + 5000); // 21 pieces, one block each
        Mem mem = new Mem();
        Bitfield firstHalf = Bitfield.empty(t.pieces());
        for (int i = 0; i < 10; i++) firstHalf.set(i);
        try (FakeSeeder half = new FakeSeeder(t, firstHalf); Download d = download(t, mem, new Events())) {
            d.resume();
            d.addPeers(List.of(half.address()));
            drive(d, () -> d.picker().haveCount() == 10);
            d.persist();
        }
        assertEquals(10, Bitfield.ofPayload(mem.load(t.hash())).count(t.pieces()));
        // damage piece 3 behind the engine's back
        try (RandomAccessFile f = new RandomAccessFile(dir.resolve("resume").toFile(), "rw")) {
            f.seek(3 * 16384L + 7);
            f.write(new byte[]{9, 9, 9});
        }
        Events ev = new Events();
        try (FakeSeeder full = FakeSeeder.complete(t); Download d = download(t, mem, ev)) {
            d.resume();
            assertEquals(9, d.picker().haveCount());
            assertFalse(d.picker().has(3));
            assertTrue(d.picker().has(9));
            assertFalse(d.picker().has(10));
            d.addPeers(List.of(full.address()));
            drive(d, () -> d.state() == Download.State.COMPLETE);
            assertEquals(t.pieces() - 9, full.requests.get(), "only the missing pieces are requested");
            assertTrue(t.writtenTo(dir));
        }
    }

    @Test void resumeWithMissingFilesRestoresNothing() throws Exception {
        TestTorrent t = TestTorrent.of("gone", 16384, 3 * 16384L);
        Mem mem = new Mem();
        mem.save(t.hash(), Bitfield.full(t.pieces()).toPayload());
        try (Download d = download(t, mem, new Events())) {
            d.resume();
            assertEquals(0, d.picker().haveCount());
            assertEquals(Download.State.RUNNING, d.state());
        }
    }

    @Test void aFullyPersistedAndIntactDownloadCompletesOnResume() throws Exception {
        TestTorrent t = TestTorrent.of("done", 16384, 3 * 16384L + 1);
        Mem mem = new Mem();
        Events ev = new Events();
        try (FakeSeeder s = FakeSeeder.complete(t); Download d = download(t, mem, new Events())) {
            d.resume();
            d.addPeers(List.of(s.address()));
            drive(d, () -> d.state() == Download.State.COMPLETE);
        }
        try (Download d = download(t, mem, ev)) {
            d.resume();
            assertEquals(Download.State.COMPLETE, d.state());
            assertTrue(ev.complete);
        }
    }

    @Test void interestedPeersAreServedOnceUnchoked() throws Exception {
        TestTorrent t = TestTorrent.of("up", 16384, 6 * 16384L);
        Bitfield some = Bitfield.empty(t.pieces());
        for (int i = 0; i < 3; i++) some.set(i);
        try (FakeSeeder seeder = new FakeSeeder(t, some); Download d = download(t, new Mem(), new Events());
             ServerSocket leech = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            d.resume();
            d.addPeers(List.of(seeder.address(), new InetSocketAddress(InetAddress.getLoopbackAddress(), leech.getLocalPort())));
            ConnectionBudget budget = new ConnectionBudget();
            d.dispatch(budget, 10);
            try (Socket s = leech.accept()) {
                FakeSeeder.handshake(s, t.infoHash());
                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                DataInputStream in = new DataInputStream(s.getInputStream());
                s.setSoTimeout(200);
                FakeSeeder.send(out, Message.INTERESTED, new byte[0]);
                boolean unchoked = false, served = false;
                long end = System.currentTimeMillis() + 15_000;
                while (!served && System.currentTimeMillis() < end) {
                    d.dispatch(budget, 10);
                    d.tick();
                    d.rechoke();
                    if (unchoked) FakeSeeder.send(out, Message.REQUEST, Message.block(1, 100, 5000)); // refused until we have the piece
                    try {
                        int len = in.readInt();
                        if (len == 0) continue;
                        int id = in.readUnsignedByte();
                        byte[] pl = new byte[len - 1];
                        in.readFully(pl);
                        if (id == Message.UNCHOKE) unchoked = true;
                        else if (id == Message.PIECE) {
                            assertEquals(1, Message.intAt(pl, 0));
                            assertEquals(100, Message.intAt(pl, 4));
                            assertArrayEquals(Arrays.copyOfRange(t.piece(1), 100, 5100), Arrays.copyOfRange(pl, 8, pl.length));
                            served = true;
                        }
                    } catch (SocketTimeoutException ignored) {
                        // keep driving
                    }
                }
                assertTrue(served, "the leecher was never served");
                assertTrue(d.progress().uploaded() >= 5000);
                // a request for a piece we do not have is refused
                long upBefore = d.progress().uploaded();
                FakeSeeder.send(out, Message.REQUEST, Message.block(5, 0, 1000));
                Thread.sleep(200);
                assertEquals(upBefore, d.progress().uploaded());
            }
        }
    }

    @Test void uploadRateLimitingDelaysServing() {
        RateLimiter r = new RateLimiter(1000);
        assertEquals(0, r.reserve(1000));
        long wait = r.reserve(500);
        assertTrue(wait > 800_000_000L && wait <= 1_000_000_000L, "second reservation waits for the first one's share: " + wait);
        r.setRate(0);
        assertEquals(0, r.reserve(1 << 20));
        assertEquals(1000 + 500 + (1 << 20), r.total());
        long t0 = System.nanoTime();
        RateLimiter slow = new RateLimiter(10_000);
        slow.acquire(5000);
        slow.acquire(1000);
        assertTrue(System.nanoTime() - t0 >= 400_000_000L);
    }

    @Test void engineSharesTheConnectionBudgetAndPersistsThroughTheStore() throws Exception {
        TestTorrent t = TestTorrent.of("engine", 32768, 70_000, 30_000);
        Events ev = new Events();
        try (Db db = new Db(dir.resolve("t.db"), 1); FakeSeeder seeder = FakeSeeder.complete(t)) {
            Store store = new Store(db);
            ConnectionBudget budget = new ConnectionBudget();
            int[] limit = {0};
            DownloadSettings s = DownloadSettings.fromMap(Map.of("downloadDir", dir.resolve("out").toString()));
            try (DownloadEngine engine = new DownloadEngine(() -> s, () -> limit[0], budget, ProgressStore.of(store, System::currentTimeMillis), ev,
                    System::currentTimeMillis, new Random(1), false)) {
                Download d = engine.start(t.hash(), t.info(), null, List.of(seeder.address()));
                engine.dispatch();
                Thread.sleep(150);
                assertEquals(0, seeder.connections.get(), "no room in the shared budget");
                assertEquals(0, budget.inUse());
                limit[0] = 5;
                long end = System.currentTimeMillis() + 20_000;
                while (d.state() == Download.State.RUNNING && System.currentTimeMillis() < end) {
                    engine.dispatch();
                    engine.tick();
                    Thread.sleep(20);
                }
                assertEquals(Download.State.COMPLETE, d.state(), d.progress().toString());
                assertTrue(t.writtenTo(dir.resolve("out")));
                db.flush();
                assertTrue(Bitfield.ofPayload(store.loadProgress(t.hash())).complete(t.pieces()));
                assertEquals(1, engine.all().size());
                assertTrue(engine.cancel(t.hash(), true));
                db.flush();
                assertNull(store.loadProgress(t.hash()));
                assertFalse(java.nio.file.Files.exists(dir.resolve("out/engine")));
                assertEquals(0, budget.inUse());
            }
        }
    }

    @Test void progressSurvivesInTheStore() {
        try (Db db = new Db(dir.resolve("p.db"), 1)) {
            Store store = new Store(db);
            assertNull(store.loadProgress("abc"));
            store.saveProgress("abc", new byte[]{(byte) 0xC0, 0x01}, 5).join();
            store.saveProgress("abc", new byte[]{(byte) 0xE0, 0x01}, 6).join();
            assertArrayEquals(new byte[]{(byte) 0xE0, 0x01}, store.loadProgress("abc"));
            store.deleteProgress("abc").join();
            assertNull(store.loadProgress("abc"));
        }
    }

    @Test void settingsComeFromTheMapAndAreValidated() {
        DownloadSettings d = DownloadSettings.fromMap(Map.of());
        assertEquals(16384, d.blockSize());
        assertEquals(0, d.maxDownloadBps());
        DownloadSettings s = DownloadSettings.fromMap(Map.of("downloadDir", "/data/dl", "downloadBlockSize", "8192", "downloadPeerRequests", "4",
                "downloadMaxRateKb", "100", "uploadMaxRateKb", "50"));
        assertEquals("/data/dl", s.downloadDir());
        assertEquals(8192, s.blockSize());
        assertEquals(4, s.peerRequests());
        assertEquals(100 * 1024, s.maxDownloadBps());
        assertEquals("50", s.toMap().get("uploadMaxRateKb"));
        assertThrows(IllegalArgumentException.class, () -> DownloadSettings.fromMap(Map.of("downloadBlockSize", "100")));
        assertThrows(IllegalArgumentException.class, () -> DownloadSettings.fromMap(Map.of("downloadPeerRequests", "0")));
        assertThrows(IllegalArgumentException.class, () -> DownloadSettings.fromMap(Map.of("downloadMaxRateKb", "x")));
        Map<String, String> env = Map.of("DOWNLOAD_DIR", "/mnt/dl", "DOWNLOAD_PEER_REQUESTS", "12", "UPLOAD_MAX_RATE_KB", "64", "DATA_DIR", dir.toString());
        DownloadSettings fromEnv = DownloadSettings.fromMap(com.torrentizer.config.ServerConfig.load(env::get).settingDefaults());
        assertEquals(12, fromEnv.peerRequests());
        assertEquals(64 * 1024, fromEnv.maxUploadBps());
        assertEquals(java.nio.file.Path.of("/mnt/dl").toString(), java.nio.file.Path.of(fromEnv.downloadDir()).toString());
    }
}
