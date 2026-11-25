package com.torrentizer.dht;

import com.torrentizer.poll.PollSchedule;
import com.torrentizer.poll.PollSettings;
import com.torrentizer.poll.TrackerHealth;
import com.torrentizer.poll.Watch;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The DHT as one more tracker: it has its own health (backoff, disabling) and its own rate limit, and it is polled for the
 * hashes whose trackers are all dead or that have too few known peers ({@code needed}). Other hashes are skipped when due.
 * Runs on one virtual thread ({@link #start}); {@link #runOnce} holds the logic and takes the time as a parameter.
 */
public final class DhtPoller implements AutoCloseable {
    /** The name under which the DHT appears among the trackers. */
    public static final String NAME = "dht";

    public interface Listener {
        void onPeers(String hash, List<InetSocketAddress> peers);

        void onHealth(TrackerHealth.Snapshot health);
    }

    public record Status(boolean enabled, TrackerHealth.Snapshot health, int hashes, long lookups, long lastLookupAt, int ratePerMin) {}

    private static final class Entry {
        final Watch watch;
        volatile long nextDue;

        Entry(Watch watch, long nextDue) {
            this.watch = watch;
            this.nextDue = nextDue;
        }
    }

    private final DhtClient client;
    private final TrackerHealth health;
    private final Supplier<DhtSettings> settings;
    private final Supplier<PollSettings> pollSettings;
    private final Predicate<String> needed;
    private final Listener listener;
    private final Random random;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Semaphore wake = new Semaphore(0);
    private volatile long nextAllowedAt;
    private volatile long lookups, lastLookupAt;
    private volatile boolean stopped;
    private Thread thread;

    public DhtPoller(DhtClient client, TrackerHealth health, Supplier<DhtSettings> settings, Supplier<PollSettings> pollSettings,
                     Predicate<String> needed, Listener listener, Random random) {
        this.client = client;
        this.health = health;
        this.settings = settings;
        this.pollSettings = pollSettings;
        this.needed = needed;
        this.listener = listener;
        this.random = random;
    }

    public void add(String hash, Watch watch, long now) {
        entries.put(hash, new Entry(watch, now + PollSchedule.startDelayMs(pollSettings.get(), random)));
        wake.release();
    }

    public void remove(String hash) { entries.remove(hash); }

    public int size() { return entries.size(); }

    public TrackerHealth health() { return health; }

    public Status status(long now) {
        return new Status(settings.get().enabled(), health.snapshot(now), entries.size(), lookups, lastLookupAt, settings.get().ratePerMin());
    }

    /** Re-enables a DHT that was disabled after repeated failures. */
    public void enable() {
        health.enable();
        wake.release();
    }

    /** Re-enables the DHT and makes every hash due at {@code now} (lookups stay rate-limited). */
    public void recheck(long now) {
        for (Entry e : entries.values()) e.nextDue = now;
        enable();
    }

    /** Looks up at most one due hash that needs the DHT. Returns when to run next (Long.MAX_VALUE: nothing to do). */
    public long runOnce(long now) {
        DhtSettings d = settings.get();
        if (!d.enabled()) return now + 5000;
        if (health.disabled()) return Long.MAX_VALUE;
        if (!health.canPoll(now)) return health.nextAttemptAt();
        if (now < nextAllowedAt) return nextAllowedAt;
        PollSettings s = pollSettings.get();

        List<Map.Entry<String, Entry>> due = new ArrayList<>();
        for (var e : entries.entrySet()) if (e.getValue().nextDue <= now) due.add(e);
        due.sort(java.util.Comparator.<Map.Entry<String, Entry>>comparingLong(e -> e.getValue().nextDue).thenComparing(Map.Entry::getKey));
        String hash = null;
        Entry entry = null;
        for (var e : due) {
            if (needed.test(e.getKey())) { hash = e.getKey(); entry = e.getValue(); break; }
            reschedule(e.getValue(), now, s); // trackers are doing fine for this hash: look again later
        }
        if (hash == null) return nextDue();

        nextAllowedAt = now + 60_000L / d.ratePerMin();
        TrackerHealth.Snapshot before = health.snapshot(now);
        try {
            List<InetSocketAddress> peers = client.lookup(hash, Duration.ofSeconds(d.lookupTimeoutSec()));
            lookups++;
            lastLookupAt = now;
            health.success(now);
            reschedule(entry, now, s);
            notifyHealth(before, now);
            if (!peers.isEmpty() && entries.containsKey(hash)) listener.onPeers(hash, peers);
        } catch (IOException e) {
            health.failure(now, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), s);
            reschedule(entry, now, s);
            notifyHealth(before, now);
            return health.disabled() ? Long.MAX_VALUE : health.nextAttemptAt();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return now + 1000;
        }
        return Math.max(nextAllowedAt, nextDue());
    }

    private void reschedule(Entry e, long now, PollSettings s) {
        e.nextDue = now + Math.max(1000, PollSchedule.jitter(PollSchedule.hashIntervalMs(now, e.watch, s), random));
    }

    private void notifyHealth(TrackerHealth.Snapshot before, long now) {
        TrackerHealth.Snapshot after = health.snapshot(now);
        if (!after.equals(before)) listener.onHealth(after);
    }

    private long nextDue() {
        long min = Long.MAX_VALUE;
        for (Entry e : entries.values()) min = Math.min(min, e.nextDue);
        return min;
    }

    public synchronized void start() {
        if (thread != null) return;
        thread = Thread.ofVirtual().name("poller-dht").start(() -> {
            while (!stopped) {
                wake.drainPermits();
                long next = runOnce(System.currentTimeMillis());
                if (stopped) break;
                long wait = next == Long.MAX_VALUE ? Long.MAX_VALUE / 4 : Math.max(50, next - System.currentTimeMillis());
                try {
                    wake.tryAcquire(Math.min(wait, 60_000), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
            }
        });
    }

    @Override
    public synchronized void close() {
        stopped = true;
        wake.release();
        if (thread != null) thread.interrupt();
        client.close();
    }
}
