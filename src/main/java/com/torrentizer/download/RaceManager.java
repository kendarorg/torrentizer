package com.torrentizer.download;

import com.torrentizer.peer.TorrentInfo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Runs the two-download race of every active group. Each group keeps two downloads going while enough ready sources exist:
 * the faster one has priority (no per-group cap), the other is throttled to a small share. Priority is re-ranked every few
 * minutes by measured speed. The first to complete wins: the other is cancelled and its data deleted. A download that
 * delivers no data for the stall timeout, or fails, is cancelled and replaced by the best remaining source.
 * Data goes to {downloadDir}/{groupId}/{hash} so that racing copies of the same content never share files.
 * Lock order: this manager's lock is taken before the host's, and the host never calls in while holding its own.
 */
public final class RaceManager implements AutoCloseable {
    public static final int RACERS = 2;
    public static final String CANCELLED_BY_USER = "download cancelled by user";
    private static final long MIN_LOSER_BPS = 16 * 1024;

    /** A candidate that can be downloaded. */
    public interface Source {
        String hash();

        String name();

        TorrentInfo info();

        /** The peers known right now (computed on demand). */
        List<InetSocketAddress> peers();
    }

    /** The groups' side: which groups race and what their ready candidates are, and what to do with the outcomes. */
    public interface Host {
        Collection<String> activeGroups();

        /** Ready sources of the group, best first. */
        List<Source> ready(String groupId);

        /** Whether the hash is still a live candidate of the group. */
        boolean live(String groupId, String hash);

        /** The download of the hash verified and completed; its files are in {@code dir}. */
        void completed(String groupId, String hash, Path dir);

        /** The download was stalled, failed or cancelled and is gone: the candidate cannot be used any more. */
        void retired(String groupId, String hash, String reason);
    }

    /** dir is the folder the torrent is written into (the download folder itself, or {hash} under it on a name clash); top is the downloaded file or folder. */
    private record Entry(String groupId, String name, Path dir, Path top) {}

    private static final class Race {
        final Set<String> active = new LinkedHashSet<>();
        final Set<String> benched = new HashSet<>();
        String priority, pinned;
        long lastRankAt;
    }

    private final DownloadEngine engine;
    private final Supplier<DownloadSettings> settings;
    private final LongSupplier clock;
    private final Host host;
    private final BiConsumer<String, Object> events;
    private final Map<String, Race> races = new HashMap<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** PRIORITY or THROTTLED per running hash; readable without the lock. */
    private final Map<String, String> labels = new java.util.concurrent.ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    /** start=false leaves {@link #tick()} to be called by hand (tests). */
    public RaceManager(DownloadEngine engine, Supplier<DownloadSettings> settings, LongSupplier clock, Host host,
                       BiConsumer<String, Object> events, boolean start) {
        this.engine = engine;
        this.settings = settings;
        this.clock = clock;
        this.host = host;
        this.events = events;
        if (start) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "download-race");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try { tick(); } catch (RuntimeException e) { System.err.println("race tick failed: " + e); }
            }, 1000, 1000, TimeUnit.MILLISECONDS);
        }
    }

    /** One pass over every active group: finish races, replace stalled downloads, fill the slots, re-rank and throttle. */
    public synchronized void tick() {
        for (String gid : List.copyOf(host.activeGroups())) tickGroup(gid);
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            Download d = engine.get(e.getKey());
            if (d != null && d.state() == Download.State.RUNNING) events.accept("download", view(e.getKey()));
        }
    }

    /** Runs one group's pass now (after its candidates changed). */
    public synchronized void tick(String groupId) { tickGroup(groupId); }

    private void tickGroup(String gid) {
        long now = clock.getAsLong();
        DownloadSettings s = settings.get();
        Race r = races.computeIfAbsent(gid, k -> {
            Race n = new Race();
            n.lastRankAt = now;
            return n;
        });
        for (String hash : List.copyOf(r.active)) {
            Download d = engine.get(hash);
            if (d == null || d.state() == Download.State.CANCELLED) { r.active.remove(hash); entries.remove(hash); continue; }
            switch (d.state()) {
                case COMPLETE -> { win(gid, r, hash); return; }
                case FAILED -> retire(gid, r, hash, "download failed: " + d.progress().error(), true);
                default -> {
                    if (!host.live(gid, hash)) release(r, hash, true);
                    else if (now - d.lastDataAt() > s.stallTimeoutSec() * 1000L)
                        retire(gid, r, hash, "stalled: no data for " + s.stallTimeoutSec() + " s", true);
                }
            }
        }
        List<Source> ready = null;
        while (r.active.size() < RACERS) {
            if (ready == null) ready = host.ready(gid);
            Source next = pick(ready, r);
            if (next == null) break;
            begin(gid, r, next);
        }
        rank(r, now, s, ready);
        throttle(r, s);
    }

    private Source pick(List<Source> ready, Race r) {
        for (Source src : ready) if (!r.active.contains(src.hash()) && !r.benched.contains(src.hash())) return src;
        for (Source src : ready) if (!r.active.contains(src.hash())) { r.benched.remove(src.hash()); return src; }
        return null;
    }

    private void begin(String gid, Race r, Source src) {
        Path base = Path.of(settings.get().downloadDir()).toAbsolutePath().normalize();
        String topName = src.info().name();
        boolean clash = entries.entrySet().stream().anyMatch(e -> !e.getKey().equals(src.hash()) && e.getValue().top().getFileName().toString().equals(topName));
        Path dir = clash || Files.isDirectory(base.resolve(src.hash())) ? base.resolve(src.hash()) : base;
        entries.put(src.hash(), new Entry(gid, src.name(), dir, dir.resolve(topName).normalize()));
        r.active.add(src.hash());
        engine.start(src.hash(), src.info(), dir, src.peers());
        events.accept("download", view(src.hash()));
    }

    /** Keeps the priority on the fastest download; a challenger must beat it by a fifth to take over. */
    private void rank(Race r, long now, DownloadSettings s, List<Source> ready) {
        List<Download> running = new ArrayList<>();
        for (String h : r.active) {
            Download d = engine.get(h);
            if (d != null && d.state() == Download.State.RUNNING) running.add(d);
        }
        if (running.isEmpty()) { r.priority = null; return; }
        Download current = null, best = null;
        for (Download d : running) {
            if (d.hash().equals(r.priority)) current = d;
            if (best == null || d.speedBps() > best.speedBps()) best = d;
        }
        if (r.pinned != null && r.active.contains(r.pinned)) r.priority = r.pinned;
        else if (current == null) r.priority = best.hash();
        else if (now - r.lastRankAt >= s.reRankSec() * 1000L) {
            if (best != current && best.speedBps() > 1.2 * current.speedBps()) r.priority = best.hash();
        }
        if (now - r.lastRankAt >= s.reRankSec() * 1000L) {
            r.lastRankAt = now;
            for (Download d : running) {
                if (ready == null) ready = host.ready(entries.get(d.hash()).groupId());
                for (Source src : ready) if (src.hash().equals(d.hash())) d.addPeers(src.peers());
            }
        }
    }

    /** The priority download runs at the per-download cap; the others get a small share of the best speed seen. */
    private void throttle(Race r, DownloadSettings s) {
        double winnerSpeed = 0;
        for (String h : r.active) {
            Download d = engine.get(h);
            if (d != null && h.equals(r.priority)) winnerSpeed = d.speedBps();
        }
        long ref = (long) Math.max(winnerSpeed, Math.max(s.maxDownloadBps(), s.perDownloadBps()));
        long loser = Math.max(MIN_LOSER_BPS, ref * s.raceSharePct() / 100);
        if (s.perDownloadBps() > 0) loser = Math.min(loser, s.perDownloadBps());
        for (String h : r.active) {
            Download d = engine.get(h);
            if (d == null) continue;
            boolean first = r.active.size() < 2 || h.equals(r.priority);
            d.setRateLimit(first ? s.perDownloadBps() : loser);
            labels.put(h, first ? "PRIORITY" : "THROTTLED");
        }
    }

    private void win(String gid, Race r, String hash) {
        for (String other : List.copyOf(r.active)) {
            if (other.equals(hash)) continue;
            discard(other, true);
        }
        r.active.clear();
        labels.remove(hash);
        races.remove(gid);
        events.accept("download", view(hash));
        host.completed(gid, hash, entries.get(hash).top());
    }

    private void retire(String gid, Race r, String hash, String reason, boolean deleteData) {
        discard(hash, deleteData);
        r.active.remove(hash);
        r.benched.remove(hash);
        if (hash.equals(r.pinned)) r.pinned = null;
        if (hash.equals(r.priority)) r.priority = null;
        host.retired(gid, hash, reason);
    }

    /** Stops the download and forgets it, deleting its data if asked. */
    private void discard(String hash, boolean deleteData) {
        Entry e = entries.remove(hash);
        labels.remove(hash);
        engine.cancel(hash, deleteData);
        if (deleteData && e != null) removeDirs(e);
    }

    /** Removes the per-hash folder used on a name clash, once empty; the download folder itself is never touched. */
    private static void removeDirs(Entry e) {
        try { if (e.dir().getFileName().toString().matches("(?i)[0-9a-f]{40}")) Files.deleteIfExists(e.dir()); }
        catch (IOException ignored) { /* not empty: not ours */ }
    }

    private void release(Race r, String hash, boolean deleteData) {
        discard(hash, deleteData);
        r.active.remove(hash);
        r.benched.remove(hash);
        if (hash.equals(r.pinned)) r.pinned = null;
        if (hash.equals(r.priority)) r.priority = null;
    }

    /** The user cancels one download: it is stopped, the candidate retired and the best remaining one takes its place. */
    public synchronized void cancelDownload(String hash, boolean deleteData) {
        Entry e = entries.get(hash);
        if (e == null) throw new NoSuchElementException("download not found");
        Download d = engine.get(hash);
        if (d != null && d.state() == Download.State.COMPLETE) {
            discard(hash, deleteData);
            events.accept("download", Map.of("hash", hash, "state", "REMOVED"));
            return;
        }
        Race r = races.get(e.groupId());
        if (r != null) retire(e.groupId(), r, hash, CANCELLED_BY_USER, deleteData);
        else { discard(hash, deleteData); host.retired(e.groupId(), hash, CANCELLED_BY_USER); }
        events.accept("download", Map.of("hash", hash, "state", "CANCELLED"));
        tickGroup(e.groupId());
    }

    /** Forgets the finished downloads of a removed group (their data stays where it is). */
    public synchronized void forgetGroup(String groupId) {
        for (String h : List.copyOf(entries.keySet())) {
            Entry e = entries.get(h);
            if (e == null || !e.groupId().equals(groupId)) continue;
            Download d = engine.get(h);
            if (d != null && d.state() == Download.State.COMPLETE) {
                discard(h, false);
                events.accept("download", Map.of("hash", h, "state", "REMOVED"));
            }
        }
    }

    /** Stops every download of the group. The data is kept (and resumable) unless asked. */
    public synchronized void stopGroup(String groupId, boolean deleteData) {
        Race r = races.remove(groupId);
        if (r == null) return;
        for (String h : List.copyOf(r.active)) {
            discard(h, deleteData);
            events.accept("download", Map.of("hash", h, "state", "CANCELLED"));
        }
    }

    /** A candidate was dropped: its download, if any, goes with its data. */
    public synchronized void drop(String groupId, String hash) {
        Race r = races.get(groupId);
        if (r != null && r.active.contains(hash)) release(r, hash, true);
        tickGroup(groupId);
    }

    /** The user's pick: it takes a slot and the priority, displacing the slower racer (whose data is kept) if both slots are used. */
    public synchronized void promote(String groupId, String hash) {
        Race r = races.get(groupId);
        if (r == null) return;
        if (!r.active.contains(hash)) {
            Source src = null;
            for (Source c : host.ready(groupId)) if (c.hash().equals(hash)) src = c;
            if (src == null) return; // not ready yet: the ranking starts it first when it is
            if (r.active.size() >= RACERS) {
                String victim = null;
                double slowest = Double.MAX_VALUE;
                for (String h : r.active) {
                    Download d = engine.get(h);
                    double sp = d == null ? -1 : d.speedBps();
                    if (sp < slowest) { slowest = sp; victim = h; }
                }
                if (victim != null) {
                    discard(victim, false);
                    r.active.remove(victim);
                    r.benched.add(victim);
                }
            }
            begin(groupId, r, src);
        }
        r.pinned = hash;
        r.priority = hash;
        throttle(r, settings.get());
    }

    /** Takes the user's pin off the hash: its download keeps running, but the priority goes back to the fastest one at the next re-rank. */
    public synchronized void unpromote(String groupId, String hash) {
        Race r = races.get(groupId);
        if (r == null || !hash.equals(r.pinned)) return;
        r.pinned = null;
    }

    // ---- views

    public synchronized List<Map<String, Object>> views() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String h : entries.keySet()) out.add(view(h));
        out.sort(Comparator.<Map<String, Object>, Integer>comparing(m -> "RUNNING".equals(m.get("state")) ? 0 : 1)
                .thenComparing(m -> -((Number) m.get("startedAt")).longValue()));
        return out;
    }

    /** PRIORITY or THROTTLED while the hash is being downloaded in a race; null otherwise. Takes no lock. */
    public String priorityOf(String hash) { return labels.get(hash); }

    public synchronized Map<String, Object> view(String hash) {
        Entry e = entries.get(hash);
        Download d = engine.get(hash);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hash", hash);
        if (e == null || d == null) { m.put("state", "GONE"); return m; }
        Download.Progress p = d.progress();
        double speed = d.speedBps();
        long left = p.totalBytes() - p.verifiedBytes();
        m.put("groupId", e.groupId());
        m.put("name", e.name());
        m.put("state", p.state().name());
        m.put("priority", priorityOf(hash));
        m.put("pieces", p.pieces());
        m.put("verified", p.verified());
        m.put("totalBytes", p.totalBytes());
        m.put("verifiedBytes", p.verifiedBytes());
        m.put("downloaded", p.downloaded());
        m.put("uploaded", p.uploaded());
        m.put("peers", p.peers());
        m.put("banned", p.banned());
        m.put("speedBps", Math.round(speed));
        m.put("etaSec", p.state() == Download.State.RUNNING && speed >= 1 ? (Object) Math.round(left / speed) : null);
        m.put("rateLimitBps", d.rateLimit());
        m.put("startedAt", d.startedAt());
        m.put("path", e.top().toString());
        m.put("error", p.error());
        return m;
    }

    @Override
    public void close() {
        if (scheduler != null) scheduler.shutdownNow();
    }
}
