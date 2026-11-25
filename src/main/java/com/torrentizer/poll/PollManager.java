package com.torrentizer.poll;

import com.torrentizer.tracker.TrackerClient;

import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Tracker groups: one poller per tracker URL, created when the first hash lists it and stopped when its last hash
 * is removed. Health outlives the poller so backoff and disabling survive a poller restart.
 */
public final class PollManager implements AutoCloseable {
    public record TrackerStatus(String url, TrackerHealth.Snapshot health, int hashes, boolean polling) {}

    private final Function<String, TrackerClient> clients;
    private final Supplier<PollSettings> settings;
    private final PollListener listener;
    private final Random random;
    private final boolean start;
    private final Map<String, TrackerPoller> pollers = new HashMap<>();
    private final Map<String, TrackerHealth> health = new HashMap<>();
    private final Map<String, List<String>> hashTrackers = new HashMap<>();

    /** clients: tracker URL to client (null = unsupported). start=false leaves the pollers to be driven by hand (tests). */
    public PollManager(Function<String, TrackerClient> clients, Supplier<PollSettings> settings, PollListener listener,
                       Map<String, TrackerHealth.Snapshot> persistedHealth, Random random, boolean start) {
        this.clients = clients;
        this.settings = settings;
        this.listener = listener;
        this.random = random;
        this.start = start;
        persistedHealth.forEach((u, s) -> health.put(u, new TrackerHealth(s)));
    }

    public static Function<String, TrackerClient> defaultClients(Supplier<PollSettings> settings) {
        return url -> TrackerClient.of(url, Duration.ofMillis(settings.get().requestTimeoutMs()));
    }

    /** Adds the hash to the tracker group of every supported tracker in the list. Returns how many it joined. */
    public synchronized int add(String hash, List<String> trackers, Watch watch) {
        remove(hash);
        long now = System.currentTimeMillis();
        List<String> joined = new ArrayList<>();
        for (String t : new LinkedHashSet<>(trackers)) {
            String url = t.trim();
            TrackerPoller p = pollers.get(url);
            if (p == null) {
                TrackerClient c = clients.apply(url);
                if (c == null) continue;
                p = new TrackerPoller(url, c, health.computeIfAbsent(url, k -> new TrackerHealth()), settings, listener, random);
                pollers.put(url, p);
                if (start) p.start();
            }
            p.add(hash, watch, now);
            joined.add(url);
        }
        if (!joined.isEmpty()) hashTrackers.put(hash, joined);
        return joined.size();
    }

    /** Removes the hash from all its tracker groups; trackers left without hashes stop. */
    public synchronized void remove(String hash) {
        List<String> urls = hashTrackers.remove(hash);
        if (urls == null) return;
        for (String url : urls) {
            TrackerPoller p = pollers.get(url);
            if (p == null) continue;
            p.remove(hash);
            if (p.isEmpty()) {
                pollers.remove(url);
                p.stop();
            }
        }
    }

    public synchronized List<TrackerStatus> trackers() {
        long now = System.currentTimeMillis();
        List<TrackerStatus> out = new ArrayList<>();
        for (var e : health.entrySet()) {
            TrackerPoller p = pollers.get(e.getKey());
            out.add(new TrackerStatus(e.getKey(), e.getValue().snapshot(now), p == null ? 0 : p.size(), p != null));
        }
        out.sort(Comparator.comparing(TrackerStatus::url));
        return out;
    }

    public synchronized TrackerHealth.Snapshot healthOf(String url) {
        TrackerHealth h = health.get(url);
        return h == null ? null : h.snapshot(System.currentTimeMillis());
    }

    /** Re-enables a disabled tracker. False if the tracker is unknown. */
    public synchronized boolean enable(String url) {
        TrackerHealth h = health.get(url);
        if (h == null) return false;
        h.enable();
        TrackerPoller p = pollers.get(url);
        if (p != null) p.wake();
        return true;
    }

    /** Resets the health of every known tracker and makes all their hashes due now. Returns how many trackers were reset. */
    public synchronized int recheckAll() {
        long now = System.currentTimeMillis();
        for (var e : health.entrySet()) {
            e.getValue().enable();
            TrackerPoller p = pollers.get(e.getKey());
            if (p != null) p.recheck(now);
        }
        return health.size();
    }

    /** Forgets the health of every tracker that has no hashes (no poller). Returns their URLs. */
    public synchronized List<String> forgetUnused() {
        List<String> out = new ArrayList<>();
        for (Iterator<String> it = health.keySet().iterator(); it.hasNext(); ) {
            String url = it.next();
            if (pollers.containsKey(url)) continue;
            it.remove();
            out.add(url);
        }
        return out;
    }

    public synchronized boolean polling(String url) { return pollers.containsKey(url); }

    public synchronized int pollerCount() { return pollers.size(); }

    synchronized TrackerPoller poller(String url) { return pollers.get(url); }

    @Override
    public synchronized void close() {
        pollers.values().forEach(TrackerPoller::stop);
        pollers.clear();
        hashTrackers.clear();
    }
}
