package com.torrentizer.group;

import com.torrentizer.dht.DhtClient;
import com.torrentizer.model.SearchResult;
import com.torrentizer.storage.Db;
import com.torrentizer.storage.Store;
import com.torrentizer.tracker.TrackerClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class GroupDhtTest {
    @TempDir Path dir;
    Db db;
    Store store;
    GroupManager gm;
    final AtomicLong now = new AtomicLong(1_000_000);
    final List<String> events = new CopyOnWriteArrayList<>();
    final List<String> lookups = new CopyOnWriteArrayList<>();
    List<InetSocketAddress> dhtPeers = List.of(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), 41001), new InetSocketAddress(InetAddress.getLoopbackAddress(), 41002));
    boolean dhtFails;

    static class Stub implements TrackerClient {
        public int maxScrapeBatch() { return 70; }
        public Map<String, Swarm> scrape(List<String> hashes) { return null; }
        public Announce announce(String hash) { return new Announce(1800, 0, 0, 0, List.of()); }
    }

    final DhtClient dht = new DhtClient() {
        public List<InetSocketAddress> lookup(String hash, Duration timeout) throws IOException {
            lookups.add(hash);
            if (dhtFails) throw new IOException("DHT unreachable");
            return dhtPeers;
        }
    };

    static String h(int i) { return String.format("%040x", i); }

    static SearchResult withTracker(int i) {
        return SearchResult.of("Item " + i, h(i), "magnet:?xt=urn:btih:" + h(i) + "&tr=udp%3A%2F%2Ft%3A1", null, 0, 0, 100, "fake");
    }

    static SearchResult noTracker(int i) {
        return SearchResult.of("Item " + i, h(i), "magnet:?xt=urn:btih:" + h(i), null, 0, 0, 100, "fake");
    }

    GroupManager manager() {
        return new GroupManager(store, (t, d) -> events.add(t), Map.of("startSpreadSec", "0"), u -> new Stub(), dht, now::get, new Random(1), false);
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
    Map<String, Object> candidate(Map<String, Object> group, int i) {
        for (Object c : (List<Object>) group.get("candidates")) if (h(i).equals(((Map<String, Object>) c).get("hash"))) return (Map<String, Object>) c;
        throw new AssertionError("no candidate " + i);
    }

    @SuppressWarnings("unchecked")
    static Object probe(Map<String, Object> c, String key) { return ((Map<String, Object>) c.get("probe")).get(key); }

    @Test void dhtPeersFeedThePeerSetAndTheProbePipeline() {
        String id = gm.create("g", "q", List.of(), null, null, List.of(withTracker(1))).group().id;
        gm.dht().runOnce(now.get());                       // trackers are alive but know no peers: the DHT is asked too
        assertEquals(List.of(h(1)), lookups);
        var c = candidate(gm.detail(id), 1);
        assertEquals(2, c.get("peers"));
        assertEquals(2, probe(c, "known"));                // handed to the probe engine
        assertEquals("ALIVE", c.get("state"));
        assertTrue(events.contains("candidate"));
    }

    @Test void hashWithEnoughPeersFromTrackersIsNotLookedUp() {
        gm.updateSettings(Map.of("dhtMinPeers", "0"));
        gm.create("g", "q", List.of(), null, null, List.of(withTracker(1)));
        gm.dht().runOnce(now.get());
        assertTrue(lookups.isEmpty());
    }

    @Test void hashWithoutAnyWorkingTrackerIsLookedUpEvenWithoutAPeerMinimum() {
        gm.updateSettings(Map.of("dhtMinPeers", "0"));
        String id = gm.create("g", "q", List.of(), null, null, List.of(noTracker(2))).group().id;
        gm.dht().runOnce(now.get());
        assertEquals(List.of(h(2)), lookups);
        assertEquals(2, candidate(gm.detail(id), 2).get("peers"));
    }

    @Test void retiredCandidatesLeaveTheDht() {
        var g = gm.create("g", "q", List.of(), null, null, List.of(noTracker(3))).group();
        gm.drop(g.id, h(3));
        assertEquals(0, gm.dht().size());
        gm.dht().runOnce(now.get());
        assertTrue(lookups.isEmpty());
    }

    @Test void trackersViewListsTheDhtWithItsHealthAndItCanBeReEnabled() {
        gm.create("g", "q", List.of(), null, null, List.of(noTracker(4)));
        dhtFails = true;
        long t = now.get();
        for (int i = 0; i < gm.settings().maxFailures(); i++) {
            t = Math.max(t, gm.dht().health().nextAttemptAt()) + 10 * 3_600_000L;
            now.set(t);
            gm.dht().runOnce(t);
        }
        Map<String, Object> row = gm.trackers().get(0);
        assertEquals("dht", row.get("url"));
        assertEquals(true, row.get("dht"));
        assertEquals("DISABLED", row.get("state"));
        assertEquals("DHT unreachable", row.get("lastError"));
        assertEquals(1, row.get("hashes"));
        dhtFails = false;
        gm.enableTracker("dht");
        assertEquals("UNKNOWN", gm.trackers().get(0).get("state"));
        assertThrows(NoSuchElementException.class, () -> gm.enableTracker("udp://nobody:1"));
    }

    @Test void dhtHealthSurvivesARestart() {
        gm.create("g", "q", List.of(), null, null, List.of(noTracker(5)));
        dhtFails = true;
        gm.dht().runOnce(now.get());
        db.flush();
        gm.close();
        gm = manager();
        gm.load();
        assertEquals("BACKOFF", gm.trackers().get(0).get("state"));
        assertEquals(1, gm.trackers().get(0).get("failures"));
        assertEquals(List.of("dht"), gm.trackers().stream().map(r -> (String) r.get("url")).filter("dht"::equals).toList());
    }

    @Test void peerExchangePeersAreRememberedOnTheCandidate() {
        String id = gm.create("g", "q", List.of(), null, null, List.of(withTracker(6))).group().id;
        gm.onPeers(h(6), List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 42001)));
        var c = candidate(gm.detail(id), 6);
        assertEquals(1, c.get("peers"));
        assertEquals(1, probe(c, "known"));
        gm.onPeers("ff".repeat(20), List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 42002))); // unknown hash: ignored
    }
}
