package com.torrentizer.group;

import com.torrentizer.model.SearchResult;
import com.torrentizer.peer.FakePeer;
import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.search.SearchService;
import com.torrentizer.storage.Db;
import com.torrentizer.storage.Store;
import com.torrentizer.tracker.TrackerClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class GroupProbeTest {
    @TempDir Path dir;
    Db db;
    Store store;
    GroupManager gm;
    final AtomicLong now = new AtomicLong(1_000_000);
    final List<String> events = new CopyOnWriteArrayList<>();
    final List<FakePeer> fakes = new ArrayList<>();
    final Map<String, List<InetSocketAddress>> announced = new HashMap<>();

    /** Tracker stub that announces the given fake peers for a hash. */
    class Stub implements TrackerClient {
        public int maxScrapeBatch() { return 70; }
        public Map<String, Swarm> scrape(List<String> hashes) { return null; }
        public Announce announce(String hash) { return new Announce(1800, 0, 1, 1, announced.getOrDefault(hash, List.of())); }
    }

    static TorrentInfo.FileEntry f(String p, long len) { return new TorrentInfo.FileEntry(p, len); }

    record Torrent(String hash, byte[] meta, int pieces) {}

    static Torrent torrent(String name, TorrentInfo.FileEntry... files) {
        byte[] meta = FakePeer.info(name, List.of(files));
        long total = Arrays.stream(files).mapToLong(TorrentInfo.FileEntry::length).sum();
        return new Torrent(TorrentInfo.sha1Hex(meta), meta, (int) ((total + 16383) / 16384));
    }

    FakePeer seed(Torrent t) throws Exception {
        FakePeer p = new FakePeer(HexFormat.of().parseHex(t.hash()), t.meta(), t.pieces());
        fakes.add(p);
        return p;
    }

    static SearchResult result(Torrent t, String name) {
        return SearchResult.of(name, t.hash(), "magnet:?xt=urn:btih:" + t.hash() + "&tr=udp%3A%2F%2Ft%3A1", null, 5, 5, 100, "fake");
    }

    @BeforeEach void setUp() {
        db = new Db(dir.resolve("g.db"), 2);
        store = new Store(db);
        gm = new GroupManager(store, (t, d) -> events.add(t), Map.of("startSpreadSec", "0", "probeConnectTimeoutMs", "1000"), u -> new Stub(), null, now::get, new Random(1), false);
    }

    @AfterEach void tearDown() {
        gm.close();
        db.close();
        fakes.forEach(FakePeer::close);
    }

    static void await(BooleanSupplier c) throws InterruptedException {
        for (int i = 0; i < 100 && !c.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(c.getAsBoolean(), "condition not reached in time");
    }

    /** Feeds the announced peers in as a poll would, then lets the probe engine work. */
    void poll(String hash) {
        gm.onPoll("udp://t:1", hash, null, new TrackerClient.Announce(1800, 0, 1, 1, announced.getOrDefault(hash, List.of())));
        gm.probes().dispatch();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> cand(String groupId, String hash) {
        for (Map<String, Object> c : (List<Map<String, Object>>) gm.detail(groupId).get("candidates")) if (c.get("hash").equals(hash)) return c;
        return null;
    }

    @Test void candidateBecomesReadyWithMetadataCheckAndSeed() throws Exception {
        Torrent t = torrent("Movie 1080p", f("Movie 1080p/movie.mkv", 20L << 20));
        FakePeer p = seed(t);
        announced.put(t.hash(), List.of(p.address()));
        var g = gm.create("g", "movie", List.of("video"), null, null, List.of(result(t, "Movie 1080p"))).group();
        poll(t.hash());
        await(() -> gm.probes().snapshot(t.hash()).seeds() == 1 && cand(g.id, t.hash()).get("state").equals("READY"));
        var c = cand(g.id, t.hash());
        assertEquals(1, c.get("confirmedSeeds"));
        assertEquals(true, c.get("checkPassed"));
        assertNull(c.get("rejectReason"));
        assertEquals(1, ((Map<?, ?>) c.get("metadata")).get("files"));
        assertTrue(events.contains("candidate"));
        // READY is not persisted: after a restart the candidate is live again and gets re-proven
        db.flush();
        assertEquals(CandidateState.ALIVE, store.loadGroups().get(0).candidates.get(t.hash()).state);
        // a ready candidate does not expire with its watch window
        now.addAndGet(48 * 3_600_000L);
        gm.sweep(now.get());
        assertEquals(CandidateState.READY, g.candidates.get(t.hash()).state);
    }

    @Test void contentCheckRejectsAndPersistsReason() throws Exception {
        Torrent t = torrent("Movie 1080p", f("Movie 1080p/movie.mkv", 20L << 20), f("Movie 1080p/setup.exe", 1L << 20));
        FakePeer p = seed(t);
        announced.put(t.hash(), List.of(p.address()));
        var g = gm.create("g", "movie", List.of(), null, null, List.of(result(t, "Movie 1080p"))).group();
        poll(t.hash());
        await(() -> g.candidates.get(t.hash()).state == CandidateState.REJECTED);
        assertTrue(g.candidates.get(t.hash()).rejectReason.contains("executable"));
        assertEquals(GroupState.NO_WORKING_SOURCE, g.state);
        assertFalse(gm.probes().registered(t.hash()));
        db.flush();
        assertTrue(store.loadGroups().get(0).candidates.get(t.hash()).rejectReason.contains("executable"));
    }

    @Test void sizeFilterIsEnforcedAgainstTheRealSize() throws Exception {
        Torrent t = torrent("Movie 1080p", f("Movie 1080p/movie.mkv", 20L << 20));
        FakePeer p = seed(t);
        announced.put(t.hash(), List.of(p.address()));
        var g = gm.create("g", "movie", List.of(), new SearchService.Size(100, "MB"), null, List.of(result(t, "Movie 1080p"))).group();
        poll(t.hash());
        await(() -> g.candidates.get(t.hash()).state == CandidateState.REJECTED);
        assertTrue(g.candidates.get(t.hash()).rejectReason.contains("below the minimum"));
    }

    @Test void reachablePeerMakesCandidateAliveButNotReadyWithoutSeed() throws Exception {
        Torrent t = torrent("Movie 1080p", f("Movie 1080p/movie.mkv", 20L << 20));
        FakePeer p = seed(t);
        p.mode = FakePeer.Mode.HAVE_NONE;
        announced.put(t.hash(), List.of(p.address()));
        var g = gm.create("g", "movie", List.of(), null, null, List.of(result(t, "Movie 1080p"))).group();
        poll(t.hash());
        await(() -> g.candidates.get(t.hash()).info != null);
        assertEquals(CandidateState.ALIVE, g.candidates.get(t.hash()).state);
        assertEquals(0, g.candidates.get(t.hash()).confirmedSeeds);
        assertEquals(1, g.candidates.get(t.hash()).reachablePeers);
    }

    @Test void settingsIncludeProbeLimits() {
        assertEquals("1000", gm.settingsMap().get("probeConnectTimeoutMs"));
        var all = gm.updateSettings(Map.of("probeGlobalConnections", "40", "probeHashConnections", "4"));
        assertEquals("40", all.get("probeGlobalConnections"));
        assertEquals(40, gm.probeSettings().globalConnections());
        assertThrows(IllegalArgumentException.class, () -> gm.updateSettings(Map.of("probeHashConnections", "100")));
        assertEquals(4, gm.probeSettings().hashConnections());
    }

    static Candidate cand(String hash, CandidateState st, int seeds, int reach, long metaMs, boolean promoted) {
        Candidate c = new Candidate(hash, hash, "m", "s", 0, List.of(), st, promoted, 0, 0, 0, 0, 0, null);
        c.confirmedSeeds = seeds;
        c.reachablePeers = reach;
        c.metadataMs = metaMs;
        return c;
    }

    @Test void rankingOrdersBySeedsThenReachableThenMetadataSpeed() {
        List<Candidate> cs = new ArrayList<>(List.of(
                cand("a-dead", CandidateState.EXPIRED, 9, 9, 1, false),
                cand("b-reach", CandidateState.ALIVE, 0, 5, 0, false),
                cand("c-seeds1-slow", CandidateState.READY, 1, 1, 5000, false),
                cand("d-seeds1-fast", CandidateState.READY, 1, 1, 100, false),
                cand("e-seeds2", CandidateState.READY, 2, 2, 9000, false),
                cand("f-seeds1-reach9", CandidateState.READY, 1, 9, 9000, false),
                cand("g-promoted", CandidateState.ALIVE, 0, 0, 0, true)));
        Collections.shuffle(cs, new Random(3));
        cs.sort(Ranking.ORDER);
        assertEquals(List.of("g-promoted", "e-seeds2", "f-seeds1-reach9", "d-seeds1-fast", "c-seeds1-slow", "b-reach", "a-dead"),
                cs.stream().map(c -> c.hash).toList());
    }
}
