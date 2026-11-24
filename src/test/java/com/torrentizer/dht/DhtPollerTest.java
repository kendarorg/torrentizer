package com.torrentizer.dht;

import com.torrentizer.poll.PollSettings;
import com.torrentizer.poll.TrackerHealth;
import com.torrentizer.poll.Watch;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class DhtPollerTest {
    static final InetSocketAddress PEER = new InetSocketAddress(InetAddress.getLoopbackAddress(), 6881);

    /** A DHT stub: records the lookups and answers from a script. */
    static class FakeDht implements DhtClient {
        final List<String> lookups = new ArrayList<>();
        List<InetSocketAddress> answer = List.of(PEER);
        boolean fail;
        Duration lastTimeout;

        public List<InetSocketAddress> lookup(String hash, Duration timeout) throws IOException {
            lookups.add(hash);
            lastTimeout = timeout;
            if (fail) throw new IOException("no network");
            return answer;
        }
    }

    final FakeDht dht = new FakeDht();
    final Map<String, List<InetSocketAddress>> found = new LinkedHashMap<>();
    final List<TrackerHealth.Snapshot> healthEvents = new ArrayList<>();
    final Set<String> needed = new HashSet<>();
    DhtSettings settings = new DhtSettings(true, 6, 10, 30);
    PollSettings poll = PollSettings.fromMap(Map.of("startSpreadSec", "0"));
    final TrackerHealth health = new TrackerHealth();
    final DhtPoller poller = new DhtPoller(dht, health, () -> settings, () -> poll, needed::contains, new DhtPoller.Listener() {
        public void onPeers(String hash, List<InetSocketAddress> peers) { found.put(hash, peers); }
        public void onHealth(TrackerHealth.Snapshot s) { healthEvents.add(s); }
    }, new Random(1));

    static String h(int i) { return String.format("%040x", i); }

    void watch(int... hashes) {
        for (int i : hashes) poller.add(h(i), new Watch(0, 0), 0);
    }

    @Test void looksUpOnlyHashesThatNeedTheDhtAndFeedsThePeersBack() {
        watch(1, 2);
        needed.add(h(2));
        poller.runOnce(1000);
        assertEquals(List.of(h(2)), dht.lookups);
        assertEquals(Map.of(h(2), List.of(PEER)), found);
        assertEquals(Duration.ofSeconds(30), dht.lastTimeout);
        assertEquals(1, poller.status(1000).lookups());
        // the skipped hash was rescheduled, not looked up later while its trackers keep doing fine
        poller.runOnce(1000 + 60_000);
        assertEquals(List.of(h(2)), dht.lookups);
    }

    @Test void rateLimitSpacesTheLookups() {
        watch(1, 2, 3);
        needed.addAll(List.of(h(1), h(2), h(3)));
        settings = new DhtSettings(true, 6, 10, 30); // one lookup every 10 s
        long next = poller.runOnce(1000);
        assertEquals(1, dht.lookups.size());
        assertEquals(11_000, next);
        poller.runOnce(5000);                                   // too early
        assertEquals(1, dht.lookups.size());
        poller.runOnce(11_000);
        assertEquals(2, dht.lookups.size());
        poller.runOnce(21_000);
        assertEquals(3, dht.lookups.size());
        poller.runOnce(31_000);                                 // everything was looked up, nothing is due again yet
        assertEquals(3, dht.lookups.size());
        settings = new DhtSettings(true, 60, 10, 30);          // changed at runtime: one per second
        assertEquals(1000, 60_000 / settings.ratePerMin());
    }

    @Test void aHashIsPolledAgainAfterItsAdaptiveInterval() {
        watch(1);
        needed.add(h(1));
        poller.runOnce(1000);
        poller.runOnce(1000 + poll.idleMs() / 2);
        assertEquals(1, dht.lookups.size());
        poller.runOnce(1000 + poll.silentMs() * 2);
        assertEquals(2, dht.lookups.size());
    }

    @Test void removedHashesAreNotLookedUp() {
        watch(1);
        needed.add(h(1));
        poller.remove(h(1));
        poller.runOnce(1000);
        assertTrue(dht.lookups.isEmpty());
        assertEquals(0, poller.size());
    }

    @Test void failuresBackOffAndEventuallyDisableTheDhtUntilEnabled() {
        watch(1);
        needed.add(h(1));
        dht.fail = true;
        long now = 1000;
        long next = poller.runOnce(now);
        assertEquals(1, dht.lookups.size());
        assertEquals(TrackerHealth.State.BACKOFF, health.snapshot(now).state());
        assertEquals(now + poll.backoffBaseMs(), next);
        poller.runOnce(now + 1000);                              // still backing off
        assertEquals(1, dht.lookups.size());
        for (int i = 0; i < poll.maxFailures(); i++) {
            now = Math.max(now, health.nextAttemptAt()) + 10 * 3_600_000L;
            poller.runOnce(now);
        }
        assertTrue(health.disabled());
        assertEquals(TrackerHealth.State.DISABLED, poller.status(now).health().state());
        int before = dht.lookups.size();
        assertEquals(Long.MAX_VALUE, poller.runOnce(now + 10 * 3_600_000L));
        assertEquals(before, dht.lookups.size());
        assertFalse(healthEvents.isEmpty());

        dht.fail = false;
        poller.enable();
        poller.runOnce(now + 20 * 3_600_000L);
        assertEquals(before + 1, dht.lookups.size());
        assertEquals(TrackerHealth.State.OK, health.snapshot(now).state());
    }

    @Test void disabledInTheSettingsMeansNoLookups() {
        watch(1);
        needed.add(h(1));
        settings = new DhtSettings(false, 6, 10, 30);
        poller.runOnce(1000);
        assertTrue(dht.lookups.isEmpty());
        settings = new DhtSettings(true, 6, 10, 30);
        poller.runOnce(2000);
        assertEquals(1, dht.lookups.size());
    }

    @Test void emptyAnswerIsASuccessNotAFailure() {
        watch(1);
        needed.add(h(1));
        dht.answer = List.of();
        poller.runOnce(1000);
        assertTrue(found.isEmpty());
        assertEquals(TrackerHealth.State.OK, health.snapshot(1000).state());
    }

    @Test void settingsRoundTripAndValidation() {
        DhtSettings d = DhtSettings.defaults();
        assertEquals(d, DhtSettings.fromMap(d.toMap()));
        assertEquals(12, DhtSettings.fromMap(Map.of("dhtRatePerMin", "12")).ratePerMin());
        assertFalse(DhtSettings.fromMap(Map.of("dhtEnabled", "false")).enabled());
        assertThrows(IllegalArgumentException.class, () -> DhtSettings.fromMap(Map.of("dhtRatePerMin", "0")));
        assertThrows(IllegalArgumentException.class, () -> DhtSettings.fromMap(Map.of("dhtMinPeers", "-1")));
        assertThrows(IllegalArgumentException.class, () -> DhtSettings.fromMap(Map.of("dhtLookupTimeoutSec", "x")));
    }
}
