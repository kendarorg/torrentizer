package com.torrentizer.poll;

import com.torrentizer.tracker.TrackerClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class PollTest {
    static String h(int i) { return String.format("%040x", i); }

    static final PollSettings S = PollSettings.fromMap(Map.of("startSpreadSec", "0"));

    /** Scriptable tracker: counts requests, answers from a map. */
    static class Fake implements TrackerClient {
        int batch = 70;
        boolean scrapeSupported = true;
        boolean failing;
        final Map<String, Swarm> swarms = new HashMap<>();
        final List<List<String>> scrapes = new CopyOnWriteArrayList<>();
        final List<String> announces = new CopyOnWriteArrayList<>();
        int intervalSec = 1800;

        public int maxScrapeBatch() { return batch; }
        public Map<String, Swarm> scrape(List<String> hashes) throws IOException {
            if (failing) throw new IOException("down");
            scrapes.add(new ArrayList<>(hashes));
            if (!scrapeSupported) return null;
            Map<String, Swarm> m = new HashMap<>();
            for (String x : hashes) if (swarms.containsKey(x)) m.put(x, swarms.get(x));
            return m;
        }
        public Announce announce(String hash) throws IOException {
            if (failing) throw new IOException("down");
            announces.add(hash);
            Swarm s = swarms.getOrDefault(hash, new Swarm(0, 0));
            return new Announce(intervalSec, 0, s.seeders(), s.leechers(), List.of());
        }
    }

    static class Rec implements PollListener {
        final List<String> polled = new ArrayList<>();
        final List<TrackerHealth.Snapshot> health = new ArrayList<>();
        public void onPoll(String t, String hash, TrackerClient.Swarm s, TrackerClient.Announce a) { polled.add(hash); }
        public void onTrackerHealth(String t, TrackerHealth.Snapshot s) { health.add(s); }
    }

    static TrackerPoller poller(Fake f, Rec r, TrackerHealth th, PollSettings s) {
        return new TrackerPoller("udp://t:1", f, th, () -> s, r, new Random(1));
    }

    @Test void backoffDoublesAndIsCapped() {
        PollSettings s = PollSettings.defaults();
        assertEquals(60_000, TrackerHealth.backoffMs(1, s));
        assertEquals(120_000, TrackerHealth.backoffMs(2, s));
        assertEquals(240_000, TrackerHealth.backoffMs(3, s));
        assertEquals(s.backoffMaxMs(), TrackerHealth.backoffMs(40, s));
    }

    @Test void healthBacksOffThenDisables() {
        PollSettings s = PollSettings.fromMap(Map.of("trackerMaxFailures", "3"));
        TrackerHealth th = new TrackerHealth();
        th.failure(1000, "x", s);
        assertFalse(th.canPoll(1000));
        assertTrue(th.canPoll(1000 + 60_000));
        assertEquals(TrackerHealth.State.BACKOFF, th.snapshot(0).state());
        th.failure(70_000, "x", s);
        th.failure(200_000, "x", s);
        assertTrue(th.disabled());
        assertFalse(th.canPoll(Long.MAX_VALUE));
        th.enable();
        assertTrue(th.canPoll(0));
        th.failure(0, "x", s);
        th.success(5);
        assertEquals(TrackerHealth.State.OK, th.snapshot(5).state());
    }

    @Test void adaptiveIntervals() {
        long now = 10 * 3_600_000L;
        assertEquals(S.activeMs(), PollSchedule.hashIntervalMs(now, new Watch(0, now - 60_000), S));
        assertEquals(S.idleMs(), PollSchedule.hashIntervalMs(now, new Watch(now - 60_000, 0), S));
        assertEquals(S.silentMs(), PollSchedule.hashIntervalMs(now, new Watch(0, 0), S));
        assertEquals(S.silentMs(), PollSchedule.hashIntervalMs(now, new Watch(0, now - 3 * 3_600_000L), S));
    }

    @Test void jitterSpreadAndWatchWindowStayInRange() {
        Random r = new Random(7);
        PollSettings s = PollSettings.defaults();
        for (int i = 0; i < 200; i++) {
            long j = PollSchedule.jitter(1000, r);
            assertTrue(j >= 900 && j <= 1100);
            long d = PollSchedule.startDelayMs(s, r);
            assertTrue(d >= 0 && d < s.startSpreadMs());
            long w = PollSchedule.watchWindowMs(s, r);
            assertTrue(w >= 6 * 3_600_000L && w <= 12 * 3_600_000L);
        }
        assertEquals(6 * 3_600_000L, s.watchMinMs());
        assertThrows(IllegalArgumentException.class, () -> PollSettings.fromMap(Map.of("watchMinHours", "5", "watchMaxHours", "2")));
    }

    @Test void scrapesInBatchesAndAnnouncesOnlyAliveOrUnknown() {
        Fake f = new Fake();
        f.batch = 2;
        f.swarms.put(h(1), new TrackerClient.Swarm(5, 1));  // alive
        f.swarms.put(h(2), new TrackerClient.Swarm(0, 0));  // dead: no announce
        // h(3), h(4), h(5): unknown to the tracker's scrape answer -> announce
        Rec rec = new Rec();
        TrackerPoller p = poller(f, rec, new TrackerHealth(), S);
        for (int i = 1; i <= 5; i++) p.add(h(i), new Watch(0, 0), 0);
        p.runOnce(0);
        assertEquals(3, f.scrapes.size());
        assertEquals(List.of(h(1), h(3), h(4), h(5)), f.announces.stream().sorted().toList());
        assertEquals(5, rec.polled.size());
    }

    @Test void announcesEverythingWhenScrapeUnsupported() {
        Fake f = new Fake();
        f.scrapeSupported = false;
        f.swarms.put(h(2), new TrackerClient.Swarm(0, 0));
        TrackerPoller p = poller(f, new Rec(), new TrackerHealth(), S);
        p.add(h(1), new Watch(0, 0), 0);
        p.add(h(2), new Watch(0, 0), 0);
        p.runOnce(0);
        assertEquals(2, f.announces.size());
    }

    @Test void respectsIntervalsBetweenPolls() {
        Fake f = new Fake();
        Rec rec = new Rec();
        TrackerPoller p = poller(f, rec, new TrackerHealth(), S);
        p.add(h(1), new Watch(0, 0), 0);
        long next = p.runOnce(0);
        assertEquals(1, rec.polled.size());
        assertTrue(next >= S.idleMs() * 9 / 10);          // adaptive interval, jittered
        assertTrue(next >= 450_000);                        // floor: a quarter of the tracker's 1800 s interval
        p.runOnce(next - 1);
        assertEquals(1, rec.polled.size());                 // not due yet
        p.runOnce(next);
        assertEquals(2, rec.polled.size());
    }

    @Test void startsAreSpreadRandomly() {
        PollSettings s = PollSettings.fromMap(Map.of("startSpreadSec", "60"));
        Fake f = new Fake();
        Rec rec = new Rec();
        TrackerPoller p = poller(f, rec, new TrackerHealth(), s);
        for (int i = 0; i < 50; i++) p.add(h(i), new Watch(0, 0), 0);
        p.runOnce(0);
        int first = rec.polled.size();
        assertTrue(first < 50);
        p.runOnce(60_000);
        assertEquals(50, rec.polled.size());
    }

    @Test void failuresBackOffAndEventuallyDisable() {
        Fake f = new Fake();
        f.failing = true;
        Rec rec = new Rec();
        PollSettings s = PollSettings.fromMap(Map.of("startSpreadSec", "0", "trackerMaxFailures", "3"));
        TrackerHealth th = new TrackerHealth();
        TrackerPoller p = poller(f, rec, th, s);
        p.add(h(1), new Watch(0, 0), 0);
        long next = p.runOnce(0);
        assertEquals(60_000, next);
        assertEquals(60_000, p.runOnce(30_000));            // still backing off: nothing sent
        next = p.runOnce(60_000);
        assertEquals(60_000 + 120_000, next);
        assertEquals(Long.MAX_VALUE, p.runOnce(180_000));   // third failure disables
        assertTrue(th.disabled());
        assertEquals(Long.MAX_VALUE, p.runOnce(Long.MAX_VALUE - 1));
        assertEquals(TrackerHealth.State.DISABLED, rec.health.get(rec.health.size() - 1).state());
        assertTrue(rec.polled.isEmpty());
    }

    @Test void removedHashesAreNotPolledAndEmptyTrackerStops() {
        Fake f = new Fake();
        Rec rec = new Rec();
        Map<String, Fake> fakes = new HashMap<>();
        PollManager m = new PollManager(u -> u.startsWith("ftp") ? null : fakes.computeIfAbsent(u, k -> new Fake()), () -> S, rec, Map.of(), new Random(1), false);
        m.add(h(1), List.of("udp://a:1", "udp://b:1", "ftp://ignored/x"), new Watch(0, 0));
        m.add(h(2), List.of("udp://a:1"), new Watch(0, 0));
        assertEquals(2, m.pollerCount());
        m.remove(h(1));
        assertEquals(1, m.pollerCount());                   // b has no hashes left
        assertTrue(m.polling("udp://a:1"));
        assertFalse(m.polling("udp://b:1"));
        m.poller("udp://a:1").runOnce(System.currentTimeMillis());
        assertEquals(List.of(h(2)), rec.polled);
        m.remove(h(2));
        assertEquals(0, m.pollerCount());
        m.close();
    }

    @Test void persistedDisabledStateSurvivesPollerRestart() {
        Rec rec = new Rec();
        var snap = new TrackerHealth.Snapshot(TrackerHealth.State.DISABLED, 8, 0, 0, "dead");
        PollManager m = new PollManager(u -> new Fake(), () -> S, rec, Map.of("udp://a:1", snap), new Random(1), false);
        m.add(h(1), List.of("udp://a:1"), new Watch(0, 0));
        assertEquals(Long.MAX_VALUE, m.poller("udp://a:1").runOnce(0));
        assertEquals(TrackerHealth.State.DISABLED, m.healthOf("udp://a:1").state());
        m.close();
    }
}
