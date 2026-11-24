package com.torrentizer.probe;

import com.torrentizer.peer.FakePeer;
import com.torrentizer.peer.TorrentInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ProbeEngineTest {
    static final List<TorrentInfo.FileEntry> FILES = List.of(new TorrentInfo.FileEntry("movie/movie.mkv", 20L << 20));
    final byte[] meta = FakePeer.info("movie", FILES);
    final String hash = TorrentInfo.sha1Hex(meta);
    final AtomicLong now = new AtomicLong(1_000_000);
    final List<FakePeer> peers = new ArrayList<>();
    final List<String> metadataEvents = new CopyOnWriteArrayList<>();
    final List<String> probeEvents = new CopyOnWriteArrayList<>();
    ProbeSettings settings = new ProbeSettings(50, 8, 1000, 1500, 5000, 60_000, 3_600_000, 3, 3, 1000);
    ProbeEngine engine;

    ProbeEngine engine() {
        return engine = new ProbeEngine(() -> settings, new ProbeListener() {
            public void onMetadata(String h, TorrentInfo info, long ms) { metadataEvents.add(h); }
            public void onProbe(String h) { probeEvents.add(h); }
        }, now::get, false);
    }

    @AfterEach void tearDown() {
        if (engine != null) engine.close();
        peers.forEach(FakePeer::close);
    }

    FakePeer peer(FakePeer.Mode mode) throws IOException {
        FakePeer p = new FakePeer(HexFormat.of().parseHex(hash), meta, 1280);
        p.mode = mode;
        peers.add(p);
        return p;
    }

    static InetSocketAddress deadAddress() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return new InetSocketAddress(InetAddress.getLoopbackAddress(), s.getLocalPort());
        }
    }

    static void await(BooleanSupplier c) throws InterruptedException {
        for (int i = 0; i < 100 && !c.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(c.getAsBoolean(), "condition not reached in time");
    }

    @Test void findsSeedAndMetadata() throws Exception {
        engine();
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        engine.register(hash, 0);
        assertEquals(1, engine.addPeers(hash, List.of(p.address())));
        assertEquals(0, engine.addPeers(hash, List.of(p.address()))); // known peers are ignored
        engine.dispatch();
        await(() -> engine.snapshot(hash).seeds() == 1 && engine.snapshot(hash).metadata());
        var sn = engine.snapshot(hash);
        assertEquals(1, sn.reachable());
        assertEquals(1, sn.tried());
        assertTrue(sn.metadataMs() >= 0);
        assertEquals(List.of(hash), metadataEvents);
        assertEquals("movie", engine.info(hash).name());
        assertFalse(probeEvents.isEmpty());
    }

    @Test void deadPeerIsRetriedWithGrowingDelaysThenNeverAgain() throws Exception {
        engine();
        engine.register(hash, 0);
        engine.addPeers(hash, List.of(deadAddress()));
        long[] gaps = new long[3];
        long last = now.get();
        for (int attempt = 1; attempt <= 3; attempt++) {
            engine.dispatch();
            final int a = attempt;
            await(() -> engine.snapshot(hash).tried() == 1 && engine.peers(hash, 1).get(0).attempts() == a
                    && engine.peers(hash, 1).get(0).state() != ProbeEngine.PeerState.CONNECTING);
            var v = engine.peers(hash, 1).get(0);
            if (attempt < 3) {
                gaps[attempt - 1] = v.nextTryAt() - now.get();
                engine.dispatch(); // not due yet: no new attempt
                Thread.sleep(100);
                assertEquals(attempt, engine.peers(hash, 1).get(0).attempts());
                now.set(v.nextTryAt());
            }
        }
        assertEquals(60_000, gaps[0]);
        assertEquals(120_000, gaps[1]);
        var v = engine.peers(hash, 1).get(0);
        assertEquals(ProbeEngine.PeerState.DEAD, v.state());
        assertEquals(1, engine.snapshot(hash).dead());
        now.set(Long.MAX_VALUE / 2);
        engine.dispatch();
        Thread.sleep(150);
        assertEquals(3, engine.peers(hash, 1).get(0).attempts()); // dead peers are never redialed
        assertTrue(last > 0);
    }

    @Test void seedIsNotRedialedAfterMetadataIsKnown() throws Exception {
        engine();
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        engine.register(hash, 0);
        engine.addPeers(hash, List.of(p.address()));
        engine.dispatch();
        await(() -> engine.snapshot(hash).seeds() == 1);
        now.addAndGet(10 * 3_600_000L);
        engine.dispatch();
        Thread.sleep(200);
        assertEquals(1, p.connections.get());
    }

    @Test void perHashLimitCapsConcurrentProbes() throws Exception {
        settings = new ProbeSettings(50, 2, 1000, 1500, 5000, 60_000, 3_600_000, 3, 3, 1000);
        engine();
        engine.register(hash, 0);
        List<InetSocketAddress> addrs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            FakePeer p = peer(FakePeer.Mode.SILENT);
            addrs.add(p.address());
        }
        engine.addPeers(hash, addrs);
        engine.dispatch();
        assertEquals(2, engine.snapshot(hash).inFlight());
        assertEquals(2, engine.inFlight());
        engine.dispatch();
        assertEquals(2, engine.snapshot(hash).inFlight());
    }

    @Test void globalBudgetIsSharedAcrossHashes() throws Exception {
        settings = new ProbeSettings(3, 2, 1000, 1500, 5000, 60_000, 3_600_000, 3, 3, 1000);
        engine();
        for (String h : List.of(hash, "22".repeat(20))) {
            engine.register(h, h.equals(hash) ? 10 : 1);
            List<InetSocketAddress> addrs = new ArrayList<>();
            for (int i = 0; i < 4; i++) addrs.add(peer(FakePeer.Mode.SILENT).address());
            engine.addPeers(h, addrs);
        }
        engine.dispatch();
        assertEquals(3, engine.inFlight());
        assertEquals(2, engine.snapshot(hash).inFlight());              // higher scrape priority is probed first
        assertEquals(1, engine.snapshot("22".repeat(20)).inFlight());
    }

    @Test void onlyOnePeerFetchesTheMetadata() throws Exception {
        engine();
        List<FakePeer> ps = new ArrayList<>();
        for (int i = 0; i < 3; i++) ps.add(peer(FakePeer.Mode.HAVE_ALL));
        engine.register(hash, 0);
        engine.addPeers(hash, ps.stream().map(FakePeer::address).toList());
        engine.dispatch();
        await(() -> engine.snapshot(hash).seeds() == 3);
        int served = ps.stream().mapToInt(p -> p.metadataRequests.get()).sum();
        assertEquals(2, served); // two pieces, requested from a single peer
        assertEquals(1, metadataEvents.size());
    }

    @Test void bitfieldReceivedBeforeMetadataIsJudgedWhenItArrives() throws Exception {
        engine();
        FakePeer fetcher = peer(FakePeer.Mode.HAVE_NONE);
        FakePeer full = peer(FakePeer.Mode.BITFIELD);
        full.bits = com.torrentizer.peer.Bitfield.full(1280);
        engine.register(hash, 0);
        engine.addPeers(hash, List.of(fetcher.address(), full.address()));
        engine.dispatch();
        await(() -> engine.snapshot(hash).metadata() && engine.snapshot(hash).seeds() == 1);
        assertEquals(2, engine.snapshot(hash).reachable());
    }

    @Test void removedHashIsForgotten() throws Exception {
        engine();
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        engine.register(hash, 0);
        engine.addPeers(hash, List.of(p.address()));
        engine.remove(hash);
        engine.dispatch();
        Thread.sleep(150);
        assertEquals(0, p.connections.get());
        assertEquals(0, engine.snapshot(hash).known());
    }

    @Test void settingsRoundTripAndValidation() {
        ProbeSettings d = ProbeSettings.defaults();
        assertEquals(d, ProbeSettings.fromMap(d.toMap()));
        assertThrows(IllegalArgumentException.class, () -> ProbeSettings.fromMap(Map.of("probeHashConnections", "500")));
        assertThrows(IllegalArgumentException.class, () -> ProbeSettings.fromMap(Map.of("probeGlobalConnections", "0")));
        assertEquals(10, ProbeSettings.fromMap(Map.of("probeGlobalConnections", "10", "probeHashConnections", "5")).globalConnections());
    }

    @Test void backoffGrowsAndCaps() {
        assertEquals(60_000, Backoff.delay(1, 60_000, 3_600_000));
        assertEquals(120_000, Backoff.delay(2, 60_000, 3_600_000));
        assertEquals(240_000, Backoff.delay(3, 60_000, 3_600_000));
        assertEquals(3_600_000, Backoff.delay(30, 60_000, 3_600_000));
    }
}
