package com.torrentizer.group;

import com.torrentizer.model.SearchResult;
import com.torrentizer.poll.TrackerHealth;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class GroupManagerTest {
    @TempDir Path dir;
    Db db;
    Store store;
    GroupManager gm;
    final AtomicLong now = new AtomicLong(1_000_000);
    final List<String> events = new ArrayList<>();
    static final String T = "udp://t:1";

    static class Stub implements TrackerClient {
        public int maxScrapeBatch() { return 70; }
        public Map<String, Swarm> scrape(List<String> hashes) { return null; }
        public Announce announce(String hash) { return null; }
    }

    static String h(int i) { return String.format("%040x", i); }

    static SearchResult r(int i) {
        return SearchResult.of("Item " + i, h(i), "magnet:?xt=urn:btih:" + h(i) + "&tr=udp%3A%2F%2Ft%3A1", null, 0, 0, 100, "fake");
    }

    GroupManager manager() {
        return new GroupManager(store, (t, d) -> events.add(t), Map.of("startSpreadSec", "0"), u -> new Stub(), null, now::get, new Random(1), false);
    }

    @BeforeEach void setUp() {
        db = new Db(dir.resolve("g.db"), 2);
        store = new Store(db);
        gm = manager();
    }

    @AfterEach void tearDown() {
        gm.close();
        db.close();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> counts(Map<String, Object> g) { return (Map<String, Object>) g.get("counts"); }

    @Test void createStoresQueryFiltersAndSelectedHashes() {
        var created = gm.create(null, "ubuntu \"22.04\"", List.of("video"), new com.torrentizer.search.SearchService.Size(50, "MB"), null,
                List.of(r(1), r(2), r(1)));
        assertEquals(1, created.skipped().size());       // duplicate in the selection
        assertEquals(2, created.group().candidates.size());
        db.flush();
        gm.close();
        GroupManager again = manager();
        again.load();
        var d = again.detail(created.group().id);
        assertEquals("ubuntu \"22.04\"", d.get("query"));
        assertEquals(List.of("video"), d.get("fileTypes"));
        assertEquals(new com.torrentizer.search.SearchService.Size(50, "MB"), d.get("minSize"));
        assertEquals(2, counts(d).get("total"));
        assertEquals(1, again.list().size());
        assertEquals(1, again.polls().pollerCount());     // resumed polling after restart
        gm = again;
    }

    @Test void rejectsEmptyAndHashAlreadyWatchedElsewhere() {
        assertThrows(IllegalArgumentException.class, () -> gm.create("x", "q", List.of(), null, null, List.of()));
        gm.create("a", "q", List.of(), null, null, List.of(r(1)));
        assertThrows(IllegalArgumentException.class, () -> gm.create("b", "q", List.of(), null, null, List.of(r(1))));
    }

    @Test void pollResultMakesCandidateAliveKeepsPeersInMemoryAndPersistsState() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1), r(2))).group();
        gm.onPoll(T, h(1), new TrackerClient.Swarm(3, 1), new TrackerClient.Announce(1800, 0, 3, 1,
                List.of(new InetSocketAddress("10.0.0.1", 6881), new InetSocketAddress("10.0.0.2", 51413))));
        Candidate c = g.candidates.get(h(1));
        assertEquals(CandidateState.ALIVE, c.state);
        assertEquals(2, c.peers.size());
        assertEquals(CandidateState.WATCHING, g.candidates.get(h(2)).state);
        assertTrue(c.watch.lastPeerAt() > 0);
        db.flush();
        var changes = store.changes(g.id, 10);
        assertTrue(changes.stream().anyMatch(m -> "ALIVE".equals(m.get("to")) && h(1).equals(m.get("hash"))));
        assertEquals(1, counts(gm.detail(g.id)).get("alive"));
        assertTrue(events.contains("candidate"));
    }

    @Test void deadScrapeLeavesCandidateWatching() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1))).group();
        gm.onPoll(T, h(1), new TrackerClient.Swarm(0, 0), null);
        assertEquals(CandidateState.WATCHING, g.candidates.get(h(1)).state);
    }

    @Test void expiryRemovesFromPollingAndMarksNoWorkingSource() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1), r(2))).group();
        long exp = g.candidates.values().stream().mapToLong(c -> c.expiresAt).max().getAsLong();
        long min = g.candidates.values().stream().mapToLong(c -> c.expiresAt).min().getAsLong();
        assertTrue(min >= now.get() + 6 * 3_600_000L && exp <= now.get() + 12 * 3_600_000L);
        gm.sweep(now.get() + 1000);
        assertEquals(GroupState.ACTIVE, g.state);
        gm.sweep(exp);
        assertEquals(GroupState.NO_WORKING_SOURCE, g.state);
        assertEquals(CandidateState.EXPIRED, g.candidates.get(h(1)).state);
        assertEquals(0, gm.polls().pollerCount());        // tracker with no hashes stopped
        db.flush();
        assertTrue(store.changes(g.id, 10).stream().anyMatch(m -> "NO_WORKING_SOURCE".equals(m.get("to"))));
        // hash is free again, adding revives the group
        gm.addCandidates(g.id, List.of(r(3)));
        assertEquals(GroupState.ACTIVE, g.state);
    }

    @Test void unpromoteTakesThePickOff() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1), r(2))).group();
        gm.promote(g.id, h(1));
        assertTrue(g.candidates.get(h(1)).promoted);
        gm.unpromote(g.id, h(1));
        assertFalse(g.candidates.get(h(1)).promoted);
        gm.unpromote(g.id, h(1)); // already off: no-op
        db.flush();
        assertTrue(store.changes(g.id, 10).stream().anyMatch(m -> "unpromoted".equals(m.get("note"))));
        gm.drop(g.id, h(1));
        assertThrows(IllegalStateException.class, () -> gm.unpromote(g.id, h(1)));
    }

    @Test void dropAndPromote() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1), r(2))).group();
        gm.promote(g.id, h(1));
        assertTrue(g.candidates.get(h(1)).promoted);
        gm.drop(g.id, h(1));
        assertEquals(CandidateState.DROPPED, g.candidates.get(h(1)).state);
        assertThrows(IllegalStateException.class, () -> gm.promote(g.id, h(1)));
        assertThrows(NoSuchElementException.class, () -> gm.drop(g.id, h(99)));
        assertThrows(NoSuchElementException.class, () -> gm.drop("nope", h(1)));
        assertEquals(GroupState.ACTIVE, g.state);
        gm.drop(g.id, h(2));
        assertEquals(GroupState.NO_WORKING_SOURCE, g.state);
    }

    @Test void cancelStopsPollingAndRecordsDataFlag() {
        var g = gm.create("a", "q", List.of(), null, null, List.of(r(1), r(2))).group();
        gm.cancel(g.id, true);
        assertEquals(GroupState.CANCELLED, g.state);
        assertTrue(g.deleteData);
        assertEquals(0, gm.polls().pollerCount());
        assertTrue(g.candidates.values().stream().noneMatch(c -> c.state.live()));
        assertThrows(IllegalStateException.class, () -> gm.cancel(g.id, false));
        assertThrows(IllegalStateException.class, () -> gm.addCandidates(g.id, List.of(r(5))));
        db.flush();
        gm.close();
        GroupManager again = manager();
        again.load();
        assertEquals("CANCELLED", again.detail(g.id).get("state"));
        assertEquals(Boolean.TRUE, again.detail(g.id).get("deleteData"));
        assertEquals(0, again.polls().pollerCount());
        gm = again;
    }

    @Test void trackerHealthAndSettingsPersist() {
        gm.onTrackerHealth(T, new TrackerHealth.Snapshot(TrackerHealth.State.BACKOFF, 2, 5, 1, "timeout"));
        gm.updateSettings(Map.of("watchMinHours", "1", "watchMaxHours", "2"));
        assertThrows(IllegalArgumentException.class, () -> gm.updateSettings(Map.of("watchMaxHours", "0")));
        db.flush();
        assertEquals(2, store.loadTrackerHealth().get(T).failures());
        gm.close();
        GroupManager again = manager();
        assertEquals(3_600_000L, again.settings().watchMinMs());
        gm = again;
    }
}
