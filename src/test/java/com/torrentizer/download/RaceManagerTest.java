package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;
import com.torrentizer.probe.ConnectionBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RaceManagerTest {
    @TempDir Path dir;
    static final String GROUP = "g1";
    DownloadEngine engine;
    RaceManager race;
    DownloadSettings settings;
    final List<FakeSeeder> seeders = new ArrayList<>();
    final List<RaceManager.Source> ready = new CopyOnWriteArrayList<>();
    final List<String> completed = new CopyOnWriteArrayList<>(), retired = new CopyOnWriteArrayList<>();
    volatile boolean groupActive = true;

    final RaceManager.Host host = new RaceManager.Host() {
        @Override public Collection<String> activeGroups() { return groupActive ? List.of(GROUP) : List.of(); }
        @Override public List<RaceManager.Source> ready(String g) { return List.copyOf(ready); }
        @Override public boolean live(String g, String hash) { return ready.stream().anyMatch(s -> s.hash().equals(hash)); }
        @Override public void completed(String g, String hash, Path d) { completed.add(hash); groupActive = false; ready.removeIf(s -> !s.hash().equals(hash)); }
        @Override public void retired(String g, String hash, String reason) { retired.add(hash + ": " + reason); ready.removeIf(s -> s.hash().equals(hash)); }
    };

    @BeforeEach void setUp() {
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "1"));
        engine = new DownloadEngine(() -> settings, () -> 100, new ConnectionBudget(), ProgressStore.NONE, new DownloadListener() {},
                System::currentTimeMillis, new Random(3), true);
        race = new RaceManager(engine, () -> settings, System::currentTimeMillis, host, (t, d) -> {}, false);
    }

    @AfterEach void tearDown() {
        engine.close();
        seeders.forEach(FakeSeeder::close);
    }

    /** A source whose seeder has the pieces if {@code seeds}, and sends nothing useful otherwise. */
    RaceManager.Source source(TestTorrent t, boolean seeds) throws IOException {
        FakeSeeder s = seeds ? FakeSeeder.complete(t) : new FakeSeeder(t, Bitfield.empty(t.pieces()));
        seeders.add(s);
        RaceManager.Source src = new RaceManager.Source() {
            @Override public String hash() { return t.hash(); }
            @Override public String name() { return t.name(); }
            @Override public com.torrentizer.peer.TorrentInfo info() { return t.info(); }
            @Override public List<InetSocketAddress> peers() { return List.of(s.address()); }
        };
        ready.add(src);
        return src;
    }

    void until(BooleanSupplier c) throws InterruptedException {
        long end = System.currentTimeMillis() + 20_000;
        while (!c.getAsBoolean() && System.currentTimeMillis() < end) { race.tick(); Thread.sleep(50); }
        assertTrue(c.getAsBoolean(), "timed out");
    }

    Path dirOf(TestTorrent t) { return dir.resolve(t.name()); }

    @Test void keepsTwoDownloadsAndThrottlesTheSecond() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 200_000), b = TestTorrent.of("b", 32768, 200_000), c = TestTorrent.of("c", 32768, 200_000);
        source(a, false); source(b, false); source(c, false);
        race.tick();
        assertEquals(2, engine.all().size());
        assertEquals("PRIORITY", race.priorityOf(a.hash()));
        assertEquals("THROTTLED", race.priorityOf(b.hash()));
        assertNull(race.priorityOf(c.hash()));
        assertEquals(0, engine.get(a.hash()).rateLimit());
        assertEquals(16 * 1024, engine.get(b.hash()).rateLimit());
        assertEquals(2, race.views().size());
    }

    @Test void winnerCancelsTheLoserAndDeletesItsData() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 300_000), b = TestTorrent.of("b", 32768, 300_000);
        source(a, true); source(b, true);
        until(() -> !completed.isEmpty());
        assertEquals(List.of(a.hash()), completed);
        assertEquals(Download.State.COMPLETE, engine.get(a.hash()).state());
        assertTrue(a.writtenTo(dir));
        assertNull(engine.get(b.hash()), "the loser is cancelled and forgotten");
        assertFalse(Files.exists(dirOf(b)), "the loser's partial data is deleted");
        assertEquals(1, race.views().size());
    }

    @Test void stalledDownloadsArePromotedAwayFromAndTheBestRemainingTakesOver() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000), b = TestTorrent.of("b", 32768, 100_000), c = TestTorrent.of("c", 32768, 100_000);
        source(a, false); source(b, false); source(c, true);
        until(() -> !completed.isEmpty());
        assertEquals(List.of(c.hash()), completed);
        assertEquals(2, retired.size());
        assertTrue(retired.stream().allMatch(r -> r.contains("stalled")), retired.toString());
        assertFalse(Files.exists(dirOf(a)));
        assertFalse(Files.exists(dirOf(b)));
    }

    @Test void cancellingADownloadKeepsOrDeletesItsDataAndPromotesTheNext() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000, 0), b = TestTorrent.of("b", 32768, 100_000, 0), c = TestTorrent.of("c", 32768, 100_000, 0);
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "600"));
        source(a, false); source(b, false); source(c, false);
        race.tick();
        assertTrue(Files.exists(dirOf(a)) && Files.exists(dirOf(b)));

        race.cancelDownload(a.hash(), false);
        assertTrue(Files.exists(dirOf(a).resolve("d/f1.bin")), "kept data stays on disk");
        assertNull(engine.get(a.hash()));
        assertTrue(retired.get(0).startsWith(a.hash()) && retired.get(0).contains("cancelled"));
        assertNotNull(engine.get(c.hash()), "the next candidate took the slot");

        race.cancelDownload(b.hash(), true);
        assertFalse(Files.exists(dirOf(b)), "deleted data is gone");
        assertThrows(NoSuchElementException.class, () -> race.cancelDownload(b.hash(), true));
    }

    @Test void cancellingAGroupKeepsOrDeletesBothDownloads() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000, 0), b = TestTorrent.of("b", 32768, 100_000, 0);
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "600"));
        source(a, false); source(b, false);
        race.tick();
        race.stopGroup(GROUP, false);
        assertTrue(engine.all().isEmpty());
        assertTrue(Files.exists(dirOf(a).resolve("d/f1.bin")) && Files.exists(dirOf(b).resolve("d/f1.bin")));

        race.tick();
        assertEquals(2, engine.all().size());
        race.stopGroup(GROUP, true);
        assertTrue(engine.all().isEmpty());
        assertFalse(Files.exists(dirOf(a)) || Files.exists(dirOf(b)));
    }

    @Test void promoteDisplacesTheSlowerRacerAndTakesPriority() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000), b = TestTorrent.of("b", 32768, 100_000), c = TestTorrent.of("c", 32768, 100_000);
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "600"));
        source(a, false); source(b, false); source(c, false);
        race.tick();
        race.promote(GROUP, c.hash());
        assertEquals("PRIORITY", race.priorityOf(c.hash()));
        assertEquals(2, engine.all().size());
        assertNotNull(engine.get(c.hash()));
        race.tick();
        assertEquals("PRIORITY", race.priorityOf(c.hash()), "a pinned download keeps the priority");
    }

    @Test void unpromoteKeepsTheDownloadButReleasesThePin() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000), b = TestTorrent.of("b", 32768, 100_000), c = TestTorrent.of("c", 32768, 100_000);
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "600"));
        source(a, false); source(b, false); source(c, false);
        race.tick();
        race.promote(GROUP, c.hash());
        race.unpromote(GROUP, c.hash());
        assertNotNull(engine.get(c.hash()), "the download keeps running");
        assertEquals(2, engine.all().size());
    }

    @Test void droppedCandidateIsCancelledWithItsData() throws Exception {
        TestTorrent a = TestTorrent.of("a", 32768, 100_000), b = TestTorrent.of("b", 32768, 100_000);
        settings = DownloadSettings.fromMap(Map.of("downloadDir", dir.toString(), "stallTimeoutSec", "600"));
        source(a, false); source(b, false);
        race.tick();
        ready.removeIf(s -> s.hash().equals(a.hash()));
        race.drop(GROUP, a.hash());
        assertNull(engine.get(a.hash()));
        assertFalse(Files.exists(dirOf(a)));
        assertNotNull(engine.get(b.hash()));
    }
}
