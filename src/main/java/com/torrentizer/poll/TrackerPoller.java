package com.torrentizer.poll;

import com.torrentizer.tracker.TrackerClient;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Polls one tracker for all hashes that list it. Each cycle scrapes the due hashes in batches, then announces only for
 * hashes that the scrape showed alive or that it did not answer for (or all, if the tracker has no scrape). Runs on
 * one virtual thread ({@link #start}); {@link #runOnce} holds the logic and takes the time as a parameter.
 */
public final class TrackerPoller {
    private static final class Entry {
        final Watch watch;
        volatile long nextDue;

        Entry(Watch watch, long nextDue) {
            this.watch = watch;
            this.nextDue = nextDue;
        }
    }

    private final String url;
    private final TrackerClient client;
    private final TrackerHealth health;
    private final Supplier<PollSettings> settings;
    private final PollListener listener;
    private final Random random;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Semaphore wake = new Semaphore(0);
    private volatile long floorUntil;
    private volatile long floorMs;
    private volatile boolean stopped;
    private Thread thread;

    public TrackerPoller(String url, TrackerClient client, TrackerHealth health, Supplier<PollSettings> settings,
                         PollListener listener, Random random) {
        this.url = url;
        this.client = client;
        this.health = health;
        this.settings = settings;
        this.listener = listener;
        this.random = random;
    }

    public String url() { return url; }

    public int size() { return entries.size(); }

    public boolean isEmpty() { return entries.isEmpty(); }

    /** Starts watching a hash; its first poll comes after a random delay so polls never fire in bursts. */
    public void add(String hash, Watch watch, long now) {
        entries.put(hash, new Entry(watch, now + PollSchedule.startDelayMs(settings.get(), random)));
        wake.release();
    }

    /** Makes the poller re-evaluate its schedule now (after the tracker was re-enabled). */
    public void wake() { wake.release(); }

    /** Makes every hash due at {@code now}, drops the tracker's interval floor and wakes the poller. */
    public void recheck(long now) {
        for (Entry e : entries.values()) e.nextDue = now;
        floorUntil = 0;
        wake.release();
    }

    public boolean remove(String hash) {
        return entries.remove(hash) != null;
    }

    /** Polls everything due at {@code now}. Returns when something is due next (Long.MAX_VALUE: nothing to do). */
    public long runOnce(long now) {
        if (health.disabled()) return Long.MAX_VALUE;
        if (!health.canPoll(now)) return health.nextAttemptAt();
        if (now < floorUntil) return floorUntil;
        PollSettings s = settings.get();
        List<String> due = new ArrayList<>();
        for (var e : entries.entrySet()) if (e.getValue().nextDue <= now) due.add(e.getKey());
        if (due.isEmpty()) return nextDue();
        Collections.sort(due);

        TrackerHealth.Snapshot before = health.snapshot(now);
        Map<String, TrackerClient.Swarm> scraped = new HashMap<>();
        try {
            for (int i = 0; i < due.size(); i += client.maxScrapeBatch()) {
                Map<String, TrackerClient.Swarm> m = client.scrape(due.subList(i, Math.min(due.size(), i + client.maxScrapeBatch())));
                if (m == null) { scraped = null; break; } // no scrape support: announce everything
                scraped.putAll(m);
            }
        } catch (IOException e) {
            return failed(now, e, before, s);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return now + 1000;
        }

        List<String> toAnnounce = new ArrayList<>();
        for (String h : due) {
            TrackerClient.Swarm sw = scraped == null ? null : scraped.get(h);
            if (sw != null && !sw.alive()) done(h, sw, null, now, s);
            else toAnnounce.add(h);
        }
        for (String h : toAnnounce) {
            if (!entries.containsKey(h)) continue; // removed while polling
            TrackerClient.Announce a;
            try {
                a = client.announce(h);
            } catch (IOException e) {
                return failed(now, e, before, s);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return now + 1000;
            }
            long floor = PollSchedule.trackerFloorMs(a.intervalSec(), a.minIntervalSec(), s);
            if (floor > floorMs) floorMs = floor;
            done(h, scraped == null ? null : scraped.get(h), a, now, s);
        }
        health.success(now);
        notifyHealth(before, now);
        floorUntil = floorMs > 0 ? now + floorMs : 0;
        return Math.max(nextDue(), floorUntil);
    }

    private void done(String hash, TrackerClient.Swarm swarm, TrackerClient.Announce announce, long now, PollSettings s) {
        Entry e = entries.get(hash);
        if (e == null) return;
        e.nextDue = now + Math.max(floorMs, PollSchedule.jitter(PollSchedule.hashIntervalMs(now, e.watch, s), random));
        listener.onPoll(url, hash, swarm, announce);
    }

    private long failed(long now, IOException e, TrackerHealth.Snapshot before, PollSettings s) {
        health.failure(now, String.valueOf(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), s);
        notifyHealth(before, now);
        return health.disabled() ? Long.MAX_VALUE : health.nextAttemptAt();
    }

    private void notifyHealth(TrackerHealth.Snapshot before, long now) {
        TrackerHealth.Snapshot after = health.snapshot(now);
        if (!after.equals(before)) listener.onTrackerHealth(url, after);
    }

    private long nextDue() {
        long min = Long.MAX_VALUE;
        for (Entry e : entries.values()) min = Math.min(min, e.nextDue);
        return min;
    }

    public synchronized void start() {
        if (thread != null) return;
        thread = Thread.ofVirtual().name("poller-" + url).start(() -> {
            while (!stopped) {
                wake.drainPermits(); // adds arriving after this point wake the wait below
                long now = System.currentTimeMillis();
                long next = runOnce(now);
                if (stopped) break;
                long wait = next == Long.MAX_VALUE ? Long.MAX_VALUE / 4 : Math.max(50, next - System.currentTimeMillis());
                try {
                    wake.tryAcquire(Math.min(wait, 60_000), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
            }
            client.close();
        });
    }

    public synchronized void stop() {
        stopped = true;
        wake.release();
        if (thread != null) thread.interrupt();
        else client.close();
    }
}
