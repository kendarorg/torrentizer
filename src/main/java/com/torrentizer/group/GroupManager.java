package com.torrentizer.group;

import com.torrentizer.dht.DhtClient;
import com.torrentizer.dht.DhtPoller;
import com.torrentizer.dht.DhtSettings;
import com.torrentizer.download.*;
import com.torrentizer.model.SearchResult;
import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.poll.*;
import com.torrentizer.probe.AdaptiveSettings;
import com.torrentizer.probe.ConnectionBudget;
import com.torrentizer.probe.ContentCheck;
import com.torrentizer.probe.ProbeEngine;
import com.torrentizer.probe.ProbeListener;
import com.torrentizer.probe.ProbeSettings;
import com.torrentizer.search.SearchService;
import com.torrentizer.storage.Store;
import com.torrentizer.tracker.TrackerClient;
import com.torrentizer.util.InfoHash;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Owns the groups and their candidates: lifecycle (create, add, drop, promote, cancel, expire), persistence of every state
 * change, the poll results coming back from the tracker pollers and the probe results coming back from the probe engine.
 * Peers and probe results are kept in memory only; the store is only ever handed writes (its single writer thread owns the database).
 * Exceptions: IllegalArgumentException = bad input, NoSuchElementException = unknown id, IllegalStateException = wrong state.
 */
public final class GroupManager implements PollListener, ProbeListener, AutoCloseable {
    public record Created(Group group, List<String> skipped) {}

    private static final int MAX_PEERS_PER_HASH = 1000;

    private final Store store;
    private final BiConsumer<String, Object> events;
    private final LongSupplier clock;
    private final Random random;
    private final Object lock = new Object();
    private final Map<String, Group> groups = new LinkedHashMap<>();
    /** Live candidates by hash: a hash is watched for one group at a time. */
    private final Map<String, Group> liveHashes = new HashMap<>();
    private final PollManager polls;
    private final Function<String, TrackerClient> scrapeClients;
    private final ProbeEngine probes;
    private final DownloadEngine downloads;
    private final RaceManager races;
    private volatile DownloadSettings downloadSettings = DownloadSettings.defaults();
    private volatile PollSettings settings = PollSettings.defaults();
    private volatile ProbeSettings probeSettings = ProbeSettings.defaults();
    private volatile DhtSettings dhtSettings = DhtSettings.defaults();
    private volatile AdaptiveSettings adaptiveSettings = AdaptiveSettings.defaults();
    private final DhtPoller dht;
    private ScheduledExecutorService sweeper;

    public GroupManager(Store store, BiConsumer<String, Object> events, Map<String, String> settingDefaults,
                        Function<String, TrackerClient> clients, DhtClient dhtClient, LongSupplier clock, Random random, boolean startPollers) {
        this.store = store;
        this.events = events;
        this.clock = clock;
        this.random = random;
        this.settings = PollSettings.fromMap(settingDefaults);
        this.probeSettings = ProbeSettings.fromMap(settingDefaults);
        this.downloadSettings = DownloadSettings.fromMap(settingDefaults);
        Map<String, String> persisted = store.loadSettings();
        Map<String, String> merged = new LinkedHashMap<>(settingDefaults);
        merged.putAll(persisted);
        try {
            PollSettings p = PollSettings.fromMap(merged);
            ProbeSettings q = ProbeSettings.fromMap(merged);
            settings = p;
            probeSettings = q;
            downloadSettings = DownloadSettings.fromMap(merged);
            dhtSettings = DhtSettings.fromMap(merged);
            adaptiveSettings = AdaptiveSettings.fromMap(merged);
        } catch (IllegalArgumentException ignored) { /* keep defaults */ }
        ensureDirs();
        Map<String, TrackerHealth.Snapshot> persistedHealth = new HashMap<>(store.loadTrackerHealth());
        TrackerHealth.Snapshot dhtHealth = persistedHealth.remove(DhtPoller.NAME);
        this.scrapeClients = clients == null ? PollManager.defaultClients(() -> settings) : clients;
        this.polls = new PollManager(scrapeClients, () -> settings, this, persistedHealth, random, startPollers);
        this.probes = new ProbeEngine(() -> probeSettings, this, clock, startPollers);
        probes.budget().configure(adaptiveSettings.policy(), probeSettings.globalConnections());
        probes.onLimitChange(() -> events.accept("connections", connections()));
        this.downloads = new DownloadEngine(() -> downloadSettings, () -> probeSettings.globalConnections(), probes.budget(),
                ProgressStore.of(store, clock), new DownloadListener() {
                    @Override public void onPeers(String hash, List<InetSocketAddress> peers) { foundPeers(hash, peers); }
                }, clock, random, startPollers);
        if (dhtClient == null) this.dht = null;
        else {
            this.dht = new DhtPoller(dhtClient, dhtHealth == null ? new TrackerHealth() : new TrackerHealth(dhtHealth), () -> dhtSettings, () -> settings,
                    this::needsDht, new DhtPoller.Listener() {
                        @Override public void onPeers(String hash, List<InetSocketAddress> peers) { foundPeers(hash, peers); }
                        @Override public void onHealth(TrackerHealth.Snapshot health) { onTrackerHealth(DhtPoller.NAME, health); }
                    }, random);
            if (startPollers) dht.start();
        }
        this.races = new RaceManager(downloads, () -> downloadSettings, clock, new RaceHost(), events, startPollers);
    }

    /** Loads groups from storage and resumes polling of live candidates. */
    public void load() {
        List<Group> loaded = store.loadGroups();
        synchronized (lock) {
            for (Group g : loaded) {
                groups.put(g.id, g);
                if (g.state != GroupState.ACTIVE) continue;
                for (Candidate c : g.candidates.values()) {
                    if (!c.state.live() || liveHashes.containsKey(c.hash)) continue;
                    liveHashes.put(c.hash, g);
                    watch(c);
                }
            }
        }
        sweep(clock.getAsLong());
    }

    /** Expires candidates every 30 seconds. */
    public void startSweeper() {
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "group-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleWithFixedDelay(() -> {
            try { sweep(clock.getAsLong()); } catch (RuntimeException e) { System.err.println("sweep failed: " + e); }
        }, 30, 30, TimeUnit.SECONDS);
    }

    private volatile ScheduledExecutorService autoChecker;

    /**
     * Every autoCheckMinutes (global setting, default 45, 0 = off) updates and rechecks the groups that are stalled: not working
     * (no working source) or active with no ready candidate. The interval is re-read after every pass, so a changed setting applies.
     */
    public void startAutoCheck(Function<SearchService.Request, List<SearchResult>> searcher) {
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "group-autocheck");
            t.setDaemon(true);
            return t;
        });
        autoChecker = ex;
        scheduleAutoCheck(ex, searcher, 10, TimeUnit.SECONDS); // first check shortly after startup, on the background thread
    }

    private void scheduleAutoCheck(ScheduledExecutorService ex, Function<SearchService.Request, List<SearchResult>> searcher, long delay, TimeUnit unit) {
        ex.schedule(() -> {
            long min = settings.autoCheckMs() / 60_000;
            try { if (min > 0) autoCheck(searcher); } catch (RuntimeException e) { System.err.println("auto check failed: " + e); }
            finally {
                long next = settings.autoCheckMs() / 60_000;
                scheduleAutoCheck(ex, searcher, next <= 0 ? 1 : next, TimeUnit.MINUTES); // off: look again in a minute
            }
        }, delay, unit);
    }

    /** Updates and rechecks every stalled group once. Returns how many groups were handled. */
    public int autoCheck(Function<SearchService.Request, List<SearchResult>> searcher) {
        List<String> ids = new ArrayList<>();
        synchronized (lock) {
            for (Group g : groups.values()) {
                if (g.updating) continue;
                if (g.state == GroupState.NO_WORKING_SOURCE) { ids.add(g.id); continue; }
                if (g.state != GroupState.ACTIVE) continue;
                boolean working = false;
                for (Candidate c : g.candidates.values()) if (c.state == CandidateState.READY) { working = true; break; }
                if (!working) ids.add(g.id);
            }
        }
        int n = 0;
        for (String id : ids) {
            try {
                recheck(id);
                update(id, searcher);
                n++;
            } catch (RuntimeException e) { System.err.println("auto check of group " + id + " skipped: " + e.getMessage()); }
        }
        if (n > 0) System.err.println("auto check: updated and rechecked " + n + " stalled group(s)");
        return n;
    }

    public Store store() { return store; }

    public PollManager polls() { return polls; }

    /** The DHT poller, or null when no DHT client was given. */
    public DhtPoller dht() { return dht; }

    public ProbeEngine probes() { return probes; }

    public DownloadEngine downloads() { return downloads; }

    public DownloadSettings downloadSettings() { return downloadSettings; }

    public RaceManager races() { return races; }

    /** The race's view of the groups. Every method takes the lock; none is called while the lock is held. */
    private final class RaceHost implements RaceManager.Host {
        @Override public Collection<String> activeGroups() {
            synchronized (lock) {
                List<String> out = new ArrayList<>();
                for (Group g : groups.values()) {
                    if (g.state != GroupState.ACTIVE) continue;
                    for (Candidate c : g.candidates.values()) if (c.state == CandidateState.READY) { out.add(g.id); break; }
                }
                return out;
            }
        }

        @Override public List<RaceManager.Source> ready(String groupId) {
            List<RaceManager.Source> out = new ArrayList<>();
            synchronized (lock) {
                Group g = groups.get(groupId);
                if (g == null || g.state != GroupState.ACTIVE) return out;
                for (Candidate c : ranked(g)) {
                    if (c.state != CandidateState.READY || c.info == null) continue;
                    out.add(new RaceManager.Source() {
                        @Override public String hash() { return c.hash; }
                        @Override public String name() { return c.name; }
                        @Override public TorrentInfo info() { return c.info; }
                        @Override public List<InetSocketAddress> peers() { return knownPeers(c.hash); }
                    });
                }
            }
            return out;
        }

        @Override public boolean live(String groupId, String hash) {
            synchronized (lock) {
                Group g = groups.get(groupId);
                Candidate c = g == null ? null : g.candidates.get(hash);
                return c == null || g.state != GroupState.ACTIVE || c.state.live();
            }
        }

        @Override public void completed(String groupId, String hash, java.nio.file.Path dir) {
            long now = clock.getAsLong();
            Group g;
            synchronized (lock) {
                g = group(groupId);
                if (g.state != GroupState.ACTIVE) return;
                Candidate won = g.candidates.get(hash);
                if (won != null) store.saveFinished(g.id, hash, won.name, won.sizeBytes, dir.toString(), now);
                if (g.renameFile) renameFinished(g, hash, dir, now);
                for (Candidate c : g.candidates.values()) {
                    if (c.hash.equals(hash)) retire(g, c, CandidateState.DOWNLOADED, "download complete and verified: " + dir, now);
                    else if (c.state.live()) retire(g, c, CandidateState.DROPPED, "another download completed", now);
                }
                setGroupState(g, GroupState.COMPLETE, "complete: " + hash, now);
            }
            events.accept("group", summary(g));
            // Removal moves files and touches the race manager, which is still inside this call: run it on its own thread.
            Thread remover = new Thread(() -> removeCompleted(groupId), "group-remove");
            remover.setDaemon(true);
            remover.start();
        }

        @Override public void retired(String groupId, String hash, String reason) {
            long now = clock.getAsLong();
            Group g;
            synchronized (lock) {
                g = groups.get(groupId);
                Candidate c = g == null ? null : g.candidates.get(hash);
                if (c == null || !c.state.live()) return;
                retire(g, c, RaceManager.CANCELLED_BY_USER.equals(reason) ? CandidateState.DROPPED : CandidateState.FAILED, reason, now);
                checkExhausted(g, now);
            }
            events.accept("group", summary(g));
        }
    }

    /** Renames the completed file to the group name; a failure is noted in the group's history and leaves the file as it is. */
    private void renameFinished(Group g, String hash, java.nio.file.Path dir, long now) {
        try {
            java.nio.file.Path to = DownloadRename.applyEntry(dir, g.name);
            store.logChange(g.id, hash, null, "renamed", to.getFileName().toString(), now);
            store.renameFinished(hash, to.getFileName().toString(), to.toString());
        } catch (java.io.IOException | RuntimeException e) {
            store.logChange(g.id, hash, null, "rename failed", e.getMessage(), now);
        }
    }

    /** Addresses of the peers the probe engine has not found dead. */
    private List<InetSocketAddress> knownPeers(String hash) {
        List<InetSocketAddress> addrs = new ArrayList<>();
        for (ProbeEngine.PeerView v : probes.peers(hash, 500)) {
            if (v.state() == ProbeEngine.PeerState.DEAD) continue;
            int i = v.address().lastIndexOf(':');
            try { addrs.add(new InetSocketAddress(v.address().substring(0, i), Integer.parseInt(v.address().substring(i + 1)))); }
            catch (RuntimeException ignored) { /* unusable address */ }
        }
        return addrs;
    }

    /** Every download the race knows, running or finished, with its group. */
    /** Downloads that completed and verified, newest first. */
    public List<Map<String, Object>> finishedDownloads() {
        return store.finished();
    }

    public List<Map<String, Object>> downloadViews() {
        List<Map<String, Object>> out = races.views();
        synchronized (lock) {
            for (Map<String, Object> m : out) {
                Group g = groups.get((String) m.get("groupId"));
                m.put("groupName", g == null ? null : g.name);
                m.put("title", g != null && g.renameFile ? g.name : null);
            }
        }
        return out;
    }

    /** Cancels one download: the candidate is dropped and the next best takes its slot. */
    public void cancelDownload(String hash, boolean deleteData) {
        races.cancelDownload(lower(hash), deleteData);
    }

    /** Cancels or removes several downloads. Returns the hashes that failed, with the reason. */
    public Map<String, String> cancelDownloads(Collection<String> hashes, boolean deleteData) {
        Map<String, String> failed = new java.util.LinkedHashMap<>();
        for (String h : hashes) {
            try { cancelDownload(h, deleteData); }
            catch (RuntimeException e) { failed.put(h, e.getMessage()); }
        }
        return failed;
    }

    public PollSettings settings() { return settings; }

    public ProbeSettings probeSettings() { return probeSettings; }

    /** All settings (polling and probing) as the strings the API and the settings table use. */
    public Map<String, String> settingsMap() {
        Map<String, String> m = new LinkedHashMap<>(settings.toMap());
        m.putAll(probeSettings.toMap());
        m.putAll(adaptiveSettings.toMap());
        m.putAll(dhtSettings.toMap());
        m.putAll(downloadSettings.toMap());
        return m;
    }

    /** Validates and applies changed settings, then persists them. Returns all settings. */
    public Map<String, String> updateSettings(Map<String, String> changes) {
        Map<String, String> merged = settingsMap();
        for (String k : changes.keySet()) if (!merged.containsKey(k)) throw new IllegalArgumentException("unknown setting: " + k);
        merged.putAll(changes);
        PollSettings s = PollSettings.fromMap(merged); // throws IllegalArgumentException
        ProbeSettings p = ProbeSettings.fromMap(merged);
        DownloadSettings d = DownloadSettings.fromMap(merged);
        DhtSettings dh = DhtSettings.fromMap(merged);
        AdaptiveSettings a = AdaptiveSettings.fromMap(merged);
        settings = s;
        probeSettings = p;
        downloadSettings = d;
        ensureDirs();
        dhtSettings = dh;
        adaptiveSettings = a;
        probes.budget().configure(a.policy(), p.globalConnections());
        Map<String, String> all = settingsMap();
        store.saveSettings(all);
        events.accept("settings", all);
        events.accept("connections", connections());
        return all;
    }

    /** The shared connection budget: in use, the limit in force, and the adaptive bounds. */
    public Map<String, Object> connections() {
        ConnectionBudget.Status st = probes.budget().status(probeSettings.globalConnections());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inUse", st.inUse());
        m.put("limit", st.limit());
        m.put("adaptive", st.adaptive());
        m.put("min", st.min());
        m.put("max", st.max());
        m.put("configured", probeSettings.globalConnections());
        m.put("failureRate", Math.round(st.failureRate() * 1000) / 1000.0);
        return m;
    }

    /** Starts polling and probing the candidate. */
    private void watch(Candidate c) {
        polls.add(c.hash, c.trackers, c.watch);
        if (dht != null) dht.add(c.hash, c.watch, clock.getAsLong());
        probes.register(c.hash, c.seeders + c.leechers);
    }

    // ---- lifecycle

    public Created create(String name, String query, List<String> fileTypes, SearchService.Size min, SearchService.Size max, List<SearchResult> results) {
        return create(name, query, fileTypes, min, max, results, false);
    }

    public Created create(String name, String query, List<String> fileTypes, SearchService.Size min, SearchService.Size max, List<SearchResult> results,
                          boolean renameFile) {
        long now = clock.getAsLong();
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String q = query == null ? "" : query.trim();
        String n = name == null || name.isBlank() ? (q.isEmpty() ? "Group " + id : q) : name.trim();
        Group g = new Group(id, n, q, fileTypes, min, max, GroupState.ACTIVE, false, now);
        g.renameFile = renameFile;
        List<String> skipped = new ArrayList<>();
        synchronized (lock) {
            addTo(g, results, now, skipped);
            if (g.candidates.isEmpty()) throw new IllegalArgumentException("no usable hashes selected");
            groups.put(id, g);
            store.insertGroup(g);
            store.logChange(id, null, null, GroupState.ACTIVE.name(), "created with " + g.candidates.size() + " candidates", now);
            for (Candidate c : g.candidates.values()) watch(c);
        }
        events.accept("group", summary(g));
        return new Created(g, skipped);
    }

    public Created addCandidates(String groupId, List<SearchResult> results) {
        long now = clock.getAsLong();
        List<String> skipped = new ArrayList<>();
        Group g;
        synchronized (lock) {
            g = group(groupId);
            if (g.state == GroupState.CANCELLED || g.state == GroupState.COMPLETE) throw new IllegalStateException("group is " + g.state.name().toLowerCase(Locale.ROOT));
            List<Candidate> before = new ArrayList<>(g.candidates.values());
            addTo(g, results, now, skipped);
            for (Candidate c : g.candidates.values()) {
                if (before.contains(c)) continue;
                store.saveCandidate(g.id, c);
                watch(c);
            }
            if (g.candidates.size() > before.size() && g.state == GroupState.NO_WORKING_SOURCE) setGroupState(g, GroupState.ACTIVE, "candidates added", now);
        }
        events.accept("group", summary(g));
        return new Created(g, skipped);
    }

    /** Builds candidates into the group; hashes already live in some group, invalid or repeated are skipped. */
    private void addTo(Group g, List<SearchResult> results, long now, List<String> skipped) {
        PollSettings s = settings;
        for (SearchResult r : results == null ? List.<SearchResult>of() : results) {
            String hash = InfoHash.normalize(r.infoHash());
            if (hash == null) hash = InfoHash.fromMagnet(r.magnet());
            if (hash == null) { skipped.add(String.valueOf(r.infoHash())); continue; }
            Candidate old = g.candidates.get(hash);
            if (liveHashes.containsKey(hash) || (old != null && old.state.live())) { skipped.add(hash); continue; }
            List<String> trackers = r.trackers().isEmpty() ? InfoHash.trackersFromMagnet(r.magnet()) : r.trackers();
            long expires = now + PollSchedule.watchWindowMs(s, random);
            Candidate c = new Candidate(hash, r.name(), r.magnet(), r.source(), r.sizeBytes(), trackers, CandidateState.WATCHING, false, now, expires, 0, 0, 0, null);
            g.candidates.put(hash, c);
            liveHashes.put(hash, g);
        }
    }

    public void cancel(String groupId, boolean deleteData) {
        long now = clock.getAsLong();
        Group g;
        synchronized (lock) {
            g = group(groupId);
            if (g.state == GroupState.CANCELLED) throw new IllegalStateException("group already cancelled");
            if (g.state == GroupState.COMPLETE) throw new IllegalStateException("group is complete");
            for (Candidate c : g.candidates.values()) if (c.state.live()) retire(g, c, CandidateState.DROPPED, "group cancelled", now);
            g.deleteData = deleteData;
            setGroupState(g, GroupState.CANCELLED, deleteData ? "cancelled, partial data deleted" : "cancelled, partial data kept", now);
        }
        races.stopGroup(groupId, deleteData);
        events.accept("group", summary(g));
    }

    /**
     * Automatic removal after completion. If moving the files fails they stay where they were downloaded (the Finished tab
     * shows that path) and the group is removed anyway: complete groups are never listed.
     */
    private void removeCompleted(String groupId) {
        try {
            remove(groupId);
        } catch (RuntimeException e) {
            System.err.println("group " + groupId + ": finished files not moved: " + e.getMessage());
            forget(groupId);
        }
    }

    /** Deletes several groups (see {@link #delete(String, boolean)}). Returns the ids that could not be deleted, with the reason. */
    public Map<String, String> delete(Collection<String> groupIds, boolean deleteData) {
        Map<String, String> failed = new java.util.LinkedHashMap<>();
        for (String id : groupIds) {
            try { delete(id, deleteData); }
            catch (RuntimeException e) { failed.put(id, e.getMessage()); }
        }
        return failed;
    }

    /**
     * Deletes a group whatever its state: live candidates are stopped, running downloads cancelled and the group with its
     * history is removed. deleteData also deletes the group's data in the download folder. A complete group's finished
     * files are moved to the completed folder, never deleted.
     */
    public void delete(String groupId, boolean deleteData) {
        long now = clock.getAsLong();
        boolean complete;
        synchronized (lock) {
            Group g = group(groupId);
            complete = g.state == GroupState.COMPLETE;
            if (!complete) for (Candidate c : g.candidates.values()) if (c.state.live()) retire(g, c, CandidateState.DROPPED, "group deleted", now);
        }
        if (complete) { remove(groupId); return; }
        races.stopGroup(groupId, deleteData);
        races.forgetGroup(groupId);
        if (deleteData) deleteTree(java.nio.file.Path.of(downloadSettings.downloadDir()).resolve(groupId));
        forget(groupId);
    }

    /** Drops the group from memory and storage. Its finished downloads stay in the Finished tab. */
    private void forget(String groupId) {
        races.forgetGroup(groupId);
        synchronized (lock) {
            groups.remove(groupId);
            store.deleteGroup(groupId);
        }
        events.accept("group", Map.of("id", groupId, "removed", true));
    }

    private static void deleteTree(java.nio.file.Path dir) {
        if (java.nio.file.Files.isRegularFile(dir)) {
            try { java.nio.file.Files.deleteIfExists(dir); } catch (java.io.IOException e) { throw new IllegalStateException("could not delete " + dir + ": " + e.getMessage()); }
            return;
        }
        if (!java.nio.file.Files.isDirectory(dir)) return;
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.walk(dir)) {
            for (java.nio.file.Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.deleteIfExists(p);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("could not delete " + dir + ": " + e.getMessage());
        }
    }

    /**
     * Removes a complete group from the list. Its finished downloads are first moved into the completed folder (unless they
     * already are there). If a move fails, nothing is removed and the group stays listed.
     */
    public void remove(String groupId) {
        List<Map<String, Object>> finished;
        Group g;
        synchronized (lock) {
            g = group(groupId);
            if (g.state != GroupState.COMPLETE) throw new IllegalStateException("only complete groups can be removed");
            finished = store.finishedOf(groupId);
        }
        java.nio.file.Path done = java.nio.file.Path.of(downloadSettings.completedDir()).toAbsolutePath().normalize();
        for (Map<String, Object> f : finished) {
            String hash = (String) f.get("hash");
            java.nio.file.Path path = java.nio.file.Path.of((String) f.get("path")).toAbsolutePath().normalize();
            if (done.equals(path.getParent())) continue; // already moved
            if (!java.nio.file.Files.exists(path)) continue; // nothing left there to move
            java.nio.file.Path entry;
            try { entry = entryOf(hash, path); }
            catch (java.io.IOException | RuntimeException e) { throw new IllegalStateException(e.getMessage()); }
            java.nio.file.Path to;
            try {
                to = DownloadRename.moveInto(entry, done);
            } catch (java.io.IOException | RuntimeException e) {
                throw new IllegalStateException("could not move " + entry.getFileName() + " to " + done + ": " + e.getMessage());
            }
            if (!entry.equals(path)) { DownloadRename.removeIfEmpty(path); DownloadRename.removeIfEmpty(path.getParent()); } // old layout: {group}/{hash}/item
            else if (isHashDir(entry.getParent())) DownloadRename.removeIfEmpty(entry.getParent()); // name clash: {hash}/item
            store.setFinishedPath(hash, to.toString());
        }
        forget(groupId);
    }

    /** Removes finished downloads from the Finished list; with deleteData their files are deleted too. Returns hash -> reason for the ones that failed. */
    public Map<String, String> removeFinished(Collection<String> hashes, boolean deleteData) {
        Map<String, String> failed = new java.util.LinkedHashMap<>();
        List<Map<String, Object>> all = store.finished();
        for (String h : hashes) {
            Map<String, Object> f = all.stream().filter(m -> h.equals(m.get("hash"))).findFirst().orElse(null);
            if (f == null) { failed.put(h, "no such finished download"); continue; }
            if (deleteData) {
                try {
                    java.nio.file.Path path = java.nio.file.Path.of((String) f.get("path")).toAbsolutePath().normalize();
                    if (java.nio.file.Files.exists(path)) deleteTree(entryOf(h, path));
                    if (isHashDir(path)) DownloadRename.removeIfEmpty(path);
                } catch (java.io.IOException | RuntimeException e) { failed.put(h, "could not delete the files: " + e.getMessage()); continue; }
            }
            store.deleteFinished(h);
        }
        return failed;
    }

    private static boolean isHashDir(java.nio.file.Path p) {
        return p != null && p.getFileName() != null && p.getFileName().toString().matches("(?i)[0-9a-f]{40}");
    }

    /** The downloaded file or folder of a finished download: its path, or for the old {group}/{hash} layout the single item inside it. */
    private static java.nio.file.Path entryOf(String hash, java.nio.file.Path path) throws java.io.IOException {
        if (!path.getFileName().toString().equalsIgnoreCase(hash) || !java.nio.file.Files.isDirectory(path)) return path;
        List<java.nio.file.Path> entries;
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(path)) { entries = s.toList(); }
        if (entries.size() != 1) throw new IllegalStateException("expected one downloaded item in " + path + ", found " + entries.size());
        return entries.get(0);
    }

    /** Renames the file or folder of a finished download on disk and in the Finished list. */
    public List<Map<String, Object>> renameFinished(String hash, String newName) {
        String name = DownloadRename.sanitize(newName);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw new IllegalArgumentException("name has no usable characters");
        Map<String, Object> f = store.finished().stream().filter(m -> hash.equals(m.get("hash"))).findFirst()
                .orElseThrow(() -> new java.util.NoSuchElementException("no such finished download"));
        java.nio.file.Path path = java.nio.file.Path.of((String) f.get("path")).toAbsolutePath().normalize();
        try {
            java.nio.file.Path entry = entryOf(hash, path);
            java.nio.file.Path target = entry.resolveSibling(name);
            if (!target.equals(entry)) {
                if (java.nio.file.Files.exists(target)) throw new IllegalStateException("a file named " + name + " already exists");
                java.nio.file.Files.move(entry, target);
            }
            store.renameFinished(hash, name, entry.equals(path) ? target.toString() : path.toString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("could not rename: " + e.getMessage());
        }
        return store.finished();
    }

    /** Creates the download and completed folders if they do not exist (at startup and whenever the settings change them). */
    private void ensureDirs() {
        for (String d : new String[] {downloadSettings.downloadDir(), downloadSettings.completedDir()}) {
            try { java.nio.file.Files.createDirectories(java.nio.file.Path.of(d)); }
            catch (java.io.IOException | RuntimeException e) { System.err.println("could not create folder " + d + ": " + e.getMessage()); }
        }
    }

    /** The folder partial and unmoved downloads are written to (current setting). */
    public String downloadDir() { return downloadSettings.downloadDir(); }

    /** The folder finished downloads are moved into (current setting). */
    public String completedDir() { return downloadSettings.completedDir(); }

    public void drop(String groupId, String hash) {
        long now = clock.getAsLong();
        Group g;
        synchronized (lock) {
            g = group(groupId);
            Candidate c = liveCandidate(g, hash);
            retire(g, c, CandidateState.DROPPED, "dropped by user", now);
            checkExhausted(g, now);
        }
        races.drop(groupId, lower(hash));
        events.accept("group", summary(g));
    }

    /** Marks the candidate as the user's pick. State only: nothing is downloaded yet. */
    public void promote(String groupId, String hash) {
        long now = clock.getAsLong();
        Group g;
        synchronized (lock) {
            g = group(groupId);
            Candidate c = liveCandidate(g, hash);
            if (!c.promoted) {
                c.promoted = true;
                store.saveCandidate(g.id, c);
                store.logChange(g.id, hash, c.state.name(), c.state.name(), "force-promoted", now);
            }
        }
        races.promote(groupId, lower(hash));
        events.accept("group", summary(g));
    }

    /** Takes the user's pick off the candidate: it is ranked by the evidence again, and a download of it no longer has a guaranteed priority. */
    public void unpromote(String groupId, String hash) {
        long now = clock.getAsLong();
        Group g;
        synchronized (lock) {
            g = group(groupId);
            Candidate c = liveCandidate(g, hash);
            if (c.promoted) {
                c.promoted = false;
                store.saveCandidate(g.id, c);
                store.logChange(g.id, hash, c.state.name(), c.state.name(), "unpromoted", now);
            }
        }
        races.unpromote(groupId, lower(hash));
        events.accept("group", summary(g));
    }

    /**
     * Gives every candidate another chance: failed, expired, rejected and dropped ones are watched again, and the ones still being
     * watched get a fresh watch window and a fresh probe. Candidates that are ready or downloading are left alone, and so are hashes
     * that another group is already watching. Returns how many were rechecked.
     */
    public int recheck(String groupId) { return recheck(groupId, h -> true); }

    private int recheck(String groupId, java.util.function.Predicate<String> only) {
        long now = clock.getAsLong();
        Group g;
        int n = 0;
        synchronized (lock) {
            g = group(groupId);
            if (g.state != GroupState.ACTIVE && g.state != GroupState.NO_WORKING_SOURCE) throw new IllegalStateException("group is " + g.state.name().toLowerCase(Locale.ROOT));
            for (Candidate c : List.copyOf(g.candidates.values())) {
                if (c.state == CandidateState.DOWNLOADED || c.state == CandidateState.READY || !only.test(c.hash)) continue;
                Group other = liveHashes.get(c.hash);
                if (other != null && other != g) continue;
                if (c.state.live()) { polls.remove(c.hash); if (dht != null) dht.remove(c.hash); probes.remove(c.hash); }
                long expires = now + PollSchedule.watchWindowMs(settings, random);
                Candidate fresh = new Candidate(c.hash, c.name, c.magnet, c.source, c.sizeBytes, c.trackers, CandidateState.WATCHING, c.promoted, now, expires, 0, 0, 0, null);
                g.candidates.put(c.hash, fresh);
                liveHashes.put(c.hash, g);
                store.saveCandidate(g.id, fresh);
                store.logChange(g.id, c.hash, c.state.name(), CandidateState.WATCHING.name(), "rechecked by user", now);
                watch(fresh);
                n++;
            }
            if (n > 0 && g.state == GroupState.NO_WORKING_SOURCE) setGroupState(g, GroupState.ACTIVE, "candidates rechecked", now);
        }
        events.accept("group", summary(g));
        return n;
    }

    /** Most names searched per update, and how many searches run at once. */
    private static final int UPDATE_MAX_NAMES = 10, UPDATE_PARALLEL = 4;

    /**
     * Starts a background update of the group and returns at once; the group shows as updating until it ends. Step 1 scrapes every known
     * tracker (and the trackers listed by the candidates) in parallel for the hashes the group already has, and rechecks the ones that
     * answer alive. Step 2 searches the exact name (as a quoted phrase) of each downloaded or downloading item, or of every candidate
     * when none was downloaded, under the group's own filters, and adds the hashes the group does not have yet.
     * @throws IllegalStateException if the group is not active or is already updating.
     */
    public void update(String groupId, Function<SearchService.Request, List<SearchResult>> searcher) {
        Group g;
        List<String> hashes = new ArrayList<>(), trackerUrls = new ArrayList<>(), names;
        synchronized (lock) {
            g = group(groupId);
            if (g.state != GroupState.ACTIVE && g.state != GroupState.NO_WORKING_SOURCE) throw new IllegalStateException("group is " + g.state.name().toLowerCase(Locale.ROOT));
            if (g.updating) throw new IllegalStateException("group is already updating");
            g.updating = true;
            Set<String> tr = new LinkedHashSet<>();
            Set<String> chosen = new LinkedHashSet<>(), every = new LinkedHashSet<>();
            for (Candidate c : g.candidates.values()) {
                hashes.add(c.hash);
                tr.addAll(c.trackers);
                if (c.name == null || c.name.isBlank()) continue;
                every.add(c.name.trim());
                if (c.state == CandidateState.DOWNLOADED || races.priorityOf(c.hash) != null) chosen.add(c.name.trim());
            }
            for (PollManager.TrackerStatus t : polls.trackers()) if (t.health().state() != TrackerHealth.State.DISABLED) tr.add(t.url());
            trackerUrls.addAll(tr);
            names = new ArrayList<>(chosen.isEmpty() ? every : chosen);
        }
        if (names.size() > UPDATE_MAX_NAMES) names = names.subList(0, UPDATE_MAX_NAMES);
        List<String> searchNames = names;
        events.accept("group", summary(g));
        Thread t = new Thread(() -> runUpdate(g, hashes, trackerUrls, searchNames, searcher), "group-update-" + g.id);
        t.setDaemon(true);
        t.start();
    }

    private void runUpdate(Group g, List<String> hashes, List<String> trackerUrls, List<String> names, Function<SearchService.Request, List<SearchResult>> searcher) {
        long now = clock.getAsLong();
        try {
            Set<String> alive = scrapeAlive(hashes, trackerUrls);
            int revived = alive.isEmpty() ? 0 : recheck(g.id, alive::contains);
            Map<String, SearchResult> found = new ConcurrentHashMap<>();
            Semaphore gate = new Semaphore(UPDATE_PARALLEL);
            int failedSearches = 0;
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> fs = new ArrayList<>();
                for (String name : names) fs.add(ex.submit(() -> {
                    gate.acquire();
                    try {
                        for (SearchResult r : searcher.apply(new SearchService.Request("\"" + name.replace("\"", " ") + "\"", g.fileTypes, g.minSize, g.maxSize))) {
                            String h = InfoHash.normalize(r.infoHash());
                            if (h == null) h = InfoHash.fromMagnet(r.magnet());
                            if (h != null) found.putIfAbsent(h, r);
                        }
                    } finally { gate.release(); }
                    return null;
                }));
                for (Future<?> f : fs) {
                    try { f.get(); } catch (ExecutionException | InterruptedException e) { failedSearches++; System.err.println("group update search failed: " + e); }
                }
            }
            List<SearchResult> fresh = new ArrayList<>();
            synchronized (lock) { for (var e : found.entrySet()) if (!g.candidates.containsKey(e.getKey())) fresh.add(e.getValue()); }
            int added = 0;
            if (!fresh.isEmpty() && (g.state == GroupState.ACTIVE || g.state == GroupState.NO_WORKING_SOURCE)) {
                int before; synchronized (lock) { before = g.candidates.size(); }
                addCandidates(g.id, fresh);
                synchronized (lock) { added = g.candidates.size() - before; }
            }
            String note = "updated: " + alive.size() + " alive on trackers (" + revived + " rechecked), " + names.size() + " name(s) searched"
                    + (failedSearches > 0 ? " (" + failedSearches + " failed)" : "") + ", " + added + " new candidate(s)";
            synchronized (lock) { store.logChange(g.id, null, g.state.name(), g.state.name(), note, now); }
        } catch (RuntimeException e) {
            System.err.println("group update failed: " + e);
            synchronized (lock) { store.logChange(g.id, null, g.state.name(), g.state.name(), "update failed: " + e.getMessage(), now); }
        } finally {
            g.updating = false;
            events.accept("group", summary(g));
        }
    }

    /** Scrapes the hashes on every tracker in parallel; returns the ones any tracker reports with seeders or leechers. */
    private Set<String> scrapeAlive(List<String> hashes, List<String> trackerUrls) {
        Set<String> alive = ConcurrentHashMap.newKeySet();
        if (hashes.isEmpty()) return alive;
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String url : trackerUrls) ex.submit(() -> {
                TrackerClient c = scrapeClients.apply(url);
                if (c == null) return null;
                try (c) {
                    int batch = Math.max(1, c.maxScrapeBatch());
                    for (int i = 0; i < hashes.size(); i += batch) {
                        Map<String, TrackerClient.Swarm> r = c.scrape(hashes.subList(i, Math.min(hashes.size(), i + batch)));
                        if (r == null) return null;
                        r.forEach((h, s) -> { if (s.alive()) alive.add(lower(h)); });
                    }
                } catch (Exception e) { /* an unreachable tracker only means fewer answers */ }
                return null;
            });
        }
        return alive;
    }

    /** Expires live candidates whose watch window ended; a group left without live candidates has no working source. */
    public void sweep(long now) {
        List<Group> changed = new ArrayList<>();
        synchronized (lock) {
            for (Group g : groups.values()) {
                if (g.state != GroupState.ACTIVE) continue;
                boolean any = false;
                for (Candidate c : g.candidates.values()) {
                    if (c.state.live() && c.state != CandidateState.READY && c.expiresAt <= now) { retire(g, c, CandidateState.EXPIRED, "watch window expired", now); any = true; }
                }
                if (any) { checkExhausted(g, now); changed.add(g); }
            }
        }
        for (Group g : changed) events.accept("group", summary(g));
    }

    private void retire(Group g, Candidate c, CandidateState to, String note, long now) {
        CandidateState from = c.state;
        c.state = to;
        liveHashes.remove(c.hash, g);
        polls.remove(c.hash);
        if (dht != null) dht.remove(c.hash);
        probes.remove(c.hash);
        store.saveCandidate(g.id, c);
        store.logChange(g.id, c.hash, from.name(), to.name(), note, now);
    }

    private void checkExhausted(Group g, long now) {
        if (g.state != GroupState.ACTIVE) return;
        for (Candidate c : g.candidates.values()) if (c.state.live()) return;
        setGroupState(g, GroupState.NO_WORKING_SOURCE, "all candidates expired or dropped", now);
    }

    private void setGroupState(Group g, GroupState to, String note, long now) {
        GroupState from = g.state;
        g.state = to;
        store.setGroupState(g.id, to, g.deleteData, now);
        store.logChange(g.id, null, from.name(), to.name(), note, now);
    }

    private static String lower(String hash) { return hash == null ? "" : hash.toLowerCase(Locale.ROOT); }

    private Group group(String id) {
        Group g = groups.get(id);
        if (g == null) throw new NoSuchElementException("group not found");
        return g;
    }

    private Candidate liveCandidate(Group g, String hash) {
        Candidate c = g.candidates.get(hash == null ? "" : hash.toLowerCase(Locale.ROOT));
        if (c == null) throw new NoSuchElementException("candidate not found");
        if (g.state != GroupState.ACTIVE || !c.state.live()) throw new IllegalStateException("candidate is not active");
        return c;
    }

    // ---- poll results

    @Override
    public void onPoll(String tracker, String hash, TrackerClient.Swarm swarm, TrackerClient.Announce announce) {
        long now = clock.getAsLong();
        Group g;
        Candidate c;
        boolean becameAlive = false, changed;
        synchronized (lock) {
            g = liveHashes.get(hash);
            c = g == null ? null : g.candidates.get(hash);
            if (c == null || !c.state.live()) return;
            int oldS = c.seeders, oldL = c.leechers, oldP = c.peers.size();
            if (announce != null) c.trackerSwarm.put(tracker, new int[]{announce.seeders(), announce.leechers()});
            else if (swarm != null) c.trackerSwarm.put(tracker, new int[]{swarm.seeders(), swarm.leechers()});
            int s = 0, l = 0;
            for (int[] v : c.trackerSwarm.values()) { s = Math.max(s, v[0]); l = Math.max(l, v[1]); }
            c.seeders = s;
            c.leechers = l;
            probes.setPriority(hash, s + l);
            if (announce != null) {
                for (InetSocketAddress p : announce.peers()) {
                    if (c.peers.size() >= MAX_PEERS_PER_HASH) break;
                    c.peers.add(p.getHostString() + ":" + p.getPort());
                }
                probes.addPeers(hash, announce.peers());
            }
            boolean seen = s + l > 0 || (announce != null && !announce.peers().isEmpty());
            if (seen) c.watch.peerSeen(now);
            if (seen && c.state == CandidateState.WATCHING) {
                c.state = CandidateState.ALIVE;
                becameAlive = true;
                store.logChange(g.id, hash, CandidateState.WATCHING.name(), CandidateState.ALIVE.name(), "peers reported by " + tracker, now);
            }
            changed = becameAlive || s != oldS || l != oldL || c.peers.size() != oldP;
            if (becameAlive || s != oldS || l != oldL) store.saveCandidate(g.id, c);
        }
        if (changed) {
            emitCandidate(g, c);
            if (becameAlive) events.accept("group", summary(g));
        }
    }

    // ---- discovery: DHT, peer exchange

    /** True if the DHT should look this hash up: every tracker of it is dead or unsupported, or it has fewer peers than dhtMinPeers. */
    private boolean needsDht(String hash) {
        synchronized (lock) {
            Group g = liveHashes.get(hash);
            Candidate c = g == null ? null : g.candidates.get(hash);
            if (c == null || !c.state.live()) return false;
            boolean trackerAlive = false;
            for (String url : c.trackers) {
                TrackerHealth.Snapshot h = polls.healthOf(url);
                if (polls.polling(url) && (h == null || h.state() == TrackerHealth.State.OK || h.state() == TrackerHealth.State.UNKNOWN)) { trackerAlive = true; break; }
            }
            return !trackerAlive || c.peers.size() < dhtSettings.minPeers();
        }
    }

    /** Peers learned from the DHT or from peer exchange: remembered on the candidate and handed to the probe engine. */
    private void foundPeers(String hash, List<InetSocketAddress> found) {
        long now = clock.getAsLong();
        Group g;
        Candidate c;
        boolean becameAlive = false, changed;
        synchronized (lock) {
            g = liveHashes.get(hash);
            c = g == null ? null : g.candidates.get(hash);
            if (c == null || !c.state.live() || found.isEmpty()) return;
            int old = c.peers.size();
            for (InetSocketAddress p : found) {
                if (c.peers.size() >= MAX_PEERS_PER_HASH) break;
                c.peers.add(p.getHostString() + ":" + p.getPort());
            }
            probes.addPeers(hash, found);
            changed = c.peers.size() != old;
            if (changed) c.watch.peerSeen(now);
            if (changed && c.state == CandidateState.WATCHING) {
                c.state = CandidateState.ALIVE;
                becameAlive = true;
                store.logChange(g.id, hash, CandidateState.WATCHING.name(), CandidateState.ALIVE.name(), "peers found by DHT or peer exchange", now);
                store.saveCandidate(g.id, c);
            }
        }
        if (changed) {
            emitCandidate(g, c);
            if (becameAlive) events.accept("group", summary(g));
        }
    }

    @Override
    public void onPeers(String hash, List<InetSocketAddress> peers) { foundPeers(hash, peers); }

    // ---- probe results

    @Override
    public void onMetadata(String hash, TorrentInfo info, long elapsedMs) {
        long now = clock.getAsLong();
        Group g;
        Candidate c;
        synchronized (lock) {
            g = liveHashes.get(hash);
            c = g == null ? null : g.candidates.get(hash);
            if (c == null || !c.state.live() || c.info != null) return;
            c.info = info;
            c.metadataMs = Math.max(1, elapsedMs);
            ContentCheck.Result res = ContentCheck.check(info, new ContentCheck.Rules(g.fileTypes,
                    g.minSize == null ? 0 : g.minSize.bytes(), g.maxSize == null ? 0 : g.maxSize.bytes(), c.name));
            c.checkPassed = res.ok();
            if (res.ok()) {
                store.logChange(g.id, hash, c.state.name(), c.state.name(), "metadata received (" + info.files().size() + " files), content check passed", now);
                refreshProbe(g, c, now);
            } else {
                c.rejectReason = res.reason();
                refreshCounts(c);
                retire(g, c, CandidateState.REJECTED, "content check failed: " + res.reason(), now);
                checkExhausted(g, now);
            }
        }
        emitCandidate(g, c);
        events.accept("group", summary(g));
    }

    @Override
    public void onProbe(String hash) {
        long now = clock.getAsLong();
        Group g;
        Candidate c;
        boolean changed;
        CandidateState before;
        synchronized (lock) {
            g = liveHashes.get(hash);
            c = g == null ? null : g.candidates.get(hash);
            if (c == null || !c.state.live()) return;
            before = c.state;
            changed = refreshProbe(g, c, now);
        }
        if (changed) {
            emitCandidate(g, c);
            if (c.state != before) events.accept("group", summary(g));
        }
    }

    private void refreshCounts(Candidate c) {
        ProbeEngine.Snapshot sn = probes.snapshot(c.hash);
        c.confirmedSeeds = sn.seeds();
        c.reachablePeers = sn.reachable();
    }

    /** Pulls the probe counts into the candidate and moves it to ALIVE or READY when the evidence is there. Holds the lock. */
    private boolean refreshProbe(Group g, Candidate c, long now) {
        int oldSeeds = c.confirmedSeeds, oldReach = c.reachablePeers;
        CandidateState oldState = c.state;
        refreshCounts(c);
        if (c.reachablePeers > 0) c.watch.peerSeen(now);
        if (c.state == CandidateState.WATCHING && c.reachablePeers > 0) {
            c.state = CandidateState.ALIVE;
            store.logChange(g.id, c.hash, CandidateState.WATCHING.name(), CandidateState.ALIVE.name(), "peer reached by a probe", now);
        }
        if ((c.state == CandidateState.WATCHING || c.state == CandidateState.ALIVE) && c.info != null && c.checkPassed && c.confirmedSeeds >= 1) {
            CandidateState from = c.state;
            c.state = CandidateState.READY;
            store.logChange(g.id, c.hash, from.name(), CandidateState.READY.name(), "ready for download: " + c.confirmedSeeds + " confirmed seed(s)", now);
        }
        boolean changed = c.state != oldState || c.confirmedSeeds != oldSeeds || c.reachablePeers != oldReach;
        if (c.state != oldState) store.saveCandidate(g.id, c);
        return changed;
    }

    private void emitCandidate(Group g, Candidate c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", g.id);
        m.put("hash", c.hash);
        m.put("state", c.state.name());
        m.put("seeders", c.seeders);
        m.put("leechers", c.leechers);
        m.put("peers", c.peers.size());
        m.put("confirmedSeeds", c.confirmedSeeds);
        m.put("reachablePeers", c.reachablePeers);
        m.put("metadata", c.info != null);
        m.put("rejectReason", c.rejectReason);
        events.accept("candidate", m);
    }

    @Override
    public void onTrackerHealth(String tracker, TrackerHealth.Snapshot health) {
        store.saveTrackerHealth(tracker, health);
        events.accept("tracker", trackerView(tracker, health));
    }

    // ---- views

    public List<Map<String, Object>> list() {
        synchronized (lock) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Group g : groups.values()) if (g.state != GroupState.COMPLETE) out.add(summary(g)); // complete ones are in Finished
            out.sort((a, b) -> Long.compare((Long) b.get("createdAt"), (Long) a.get("createdAt")));
            return out;
        }
    }

    public Map<String, Object> detail(String id) {
        Map<String, Object> m;
        synchronized (lock) {
            Group g = group(id);
            m = summary(g);
            m.put("fileTypes", g.fileTypes);
            m.put("minSize", g.minSize);
            m.put("maxSize", g.maxSize);
            List<Map<String, Object>> cs = new ArrayList<>();
            for (Candidate c : ranked(g)) cs.add(candidateView(c));
            m.put("candidates", cs);
        }
        m.put("changes", store.changes(id, 100));
        return m;
    }

    private List<Candidate> ranked(Group g) {
        List<Candidate> cs = new ArrayList<>(g.candidates.values());
        cs.sort(Ranking.ORDER);
        return cs;
    }

    private Map<String, Object> summary(Group g) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> counts = new LinkedHashMap<>();
        int total = 0, watching = 0, alive = 0, ready = 0, rejected = 0, expired = 0, dropped = 0, failed = 0, downloaded = 0;
        List<Map<String, Object>> best = new ArrayList<>();
        synchronized (lock) {
            for (Candidate c : g.candidates.values()) {
                total++;
                switch (c.state) {
                    case WATCHING -> watching++;
                    case ALIVE -> alive++;
                    case READY -> ready++;
                    case REJECTED -> rejected++;
                    case EXPIRED -> expired++;
                    case DROPPED -> dropped++;
                    case FAILED -> failed++;
                    case DOWNLOADED -> downloaded++;
                }
            }
            for (Candidate c : ranked(g)) {
                if ((!c.state.live() && c.state != CandidateState.DOWNLOADED) || best.size() >= 3) continue;
                best.add(Map.of("hash", c.hash, "name", String.valueOf(c.name), "state", c.state.name(), "promoted", c.promoted,
                        "seeders", c.seeders, "leechers", c.leechers, "peers", c.peers.size(),
                        "confirmedSeeds", c.confirmedSeeds, "reachablePeers", c.reachablePeers));
            }
        }
        counts.put("total", total); counts.put("watching", watching); counts.put("alive", alive); counts.put("ready", ready); counts.put("rejected", rejected);
        counts.put("expired", expired); counts.put("dropped", dropped); counts.put("failed", failed); counts.put("downloaded", downloaded);
        m.put("id", g.id);
        m.put("name", g.name);
        m.put("query", g.query);
        m.put("state", g.state.name());
        m.put("createdAt", g.createdAt);
        m.put("deleteData", g.deleteData);
        m.put("updating", g.updating);
        m.put("counts", counts);
        m.put("best", best);
        return m;
    }

    private Map<String, Object> candidateView(Candidate c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hash", c.hash);
        m.put("name", c.name);
        m.put("sizeBytes", c.sizeBytes);
        m.put("source", c.source);
        m.put("state", c.state.name());
        m.put("promoted", c.promoted);
        m.put("download", races.priorityOf(c.hash));
        m.put("seeders", c.seeders);
        m.put("leechers", c.leechers);
        m.put("peers", c.peers.size());
        m.put("peerSample", c.peers.stream().limit(10).toList());
        m.put("confirmedSeeds", c.confirmedSeeds);
        m.put("reachablePeers", c.reachablePeers);
        ProbeEngine.Snapshot sn = c.state.live() ? probes.snapshot(c.hash) : null;
        Map<String, Object> pr = new LinkedHashMap<>();
        pr.put("known", sn == null ? 0 : sn.known());
        pr.put("tried", sn == null ? 0 : sn.tried());
        pr.put("dead", sn == null ? 0 : sn.dead());
        pr.put("inFlight", sn == null ? 0 : sn.inFlight());
        pr.put("peers", c.state.live() ? probes.peers(c.hash, 10) : List.of());
        m.put("probe", pr);
        TorrentInfo info = c.info;
        if (info != null) {
            Map<String, Object> md = new LinkedHashMap<>();
            md.put("name", info.name());
            md.put("files", info.files().size());
            md.put("totalSize", info.totalSize());
            md.put("pieces", info.pieces());
            md.put("arrivedAfterMs", c.metadataMs);
            md.put("fileSample", info.files().stream().limit(10).map(f -> Map.of("path", f.path(), "length", f.length())).toList());
            m.put("metadata", md);
        } else m.put("metadata", null);
        m.put("checkPassed", info == null ? null : c.checkPassed);
        m.put("rejectReason", c.rejectReason);
        m.put("addedAt", c.addedAt);
        m.put("expiresAt", c.expiresAt);
        m.put("lastPeerAt", c.watch.lastPeerAt());
        List<Map<String, Object>> ts = new ArrayList<>();
        for (String url : c.trackers) {
            Map<String, Object> t = trackerView(url, polls.healthOf(url));
            int[] sw = c.trackerSwarm.get(url);
            t.put("seeders", sw == null ? null : sw[0]);
            t.put("leechers", sw == null ? null : sw[1]);
            ts.add(t);
        }
        m.put("trackers", ts);
        return m;
    }

    private Map<String, Object> trackerView(String url, TrackerHealth.Snapshot h) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("url", url);
        t.put("state", h == null ? "UNKNOWN" : h.state().name());
        t.put("failures", h == null ? 0 : h.failures());
        t.put("nextAttemptAt", h == null ? 0 : h.nextAttemptAt());
        t.put("lastOkAt", h == null ? 0 : h.lastOkAt());
        t.put("lastError", h == null ? null : h.lastError());
        return t;
    }

    /** Re-enables a tracker (or the DHT, "dht") that was disabled after repeated failures. */
    public void enableTracker(String url) {
        TrackerHealth.Snapshot snap;
        if (DhtPoller.NAME.equals(url) && dht != null) {
            dht.enable();
            snap = dht.health().snapshot(clock.getAsLong());
        } else {
            if (!polls.enable(url)) throw new NoSuchElementException("tracker not found");
            snap = polls.healthOf(url);
        }
        onTrackerHealth(url, snap);
    }

    /** Resets every tracker (and the DHT) and makes all their hashes due now. Returns how many were reset. */
    public int recheckAllTrackers() {
        int n = polls.recheckAll();
        for (PollManager.TrackerStatus s : polls.trackers()) onTrackerHealth(s.url(), s.health());
        if (dht != null) {
            dht.recheck(clock.getAsLong());
            onTrackerHealth(DhtPoller.NAME, dht.health().snapshot(clock.getAsLong()));
            n++;
        }
        return n;
    }

    /**
     * Forgets the trackers that no watched hash lists any more, with their health (failures, backoff, disabled state).
     * They come back with a clean record when a new candidate lists them. Returns how many were removed.
     */
    public int clearUnusedTrackers() {
        List<String> removed = polls.forgetUnused();
        for (String url : removed) store.deleteTrackerHealth(url);
        return removed.size();
    }

    public List<Map<String, Object>> trackers() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (dht != null) {
            DhtPoller.Status st = dht.status(clock.getAsLong());
            Map<String, Object> t = trackerView(DhtPoller.NAME, st.health());
            t.put("hashes", st.hashes());
            t.put("polling", st.enabled());
            t.put("dht", true);
            t.put("lookups", st.lookups());
            t.put("lastLookupAt", st.lastLookupAt());
            t.put("ratePerMin", st.ratePerMin());
            out.add(t);
        }
        for (PollManager.TrackerStatus s : polls.trackers()) {
            Map<String, Object> t = trackerView(s.url(), s.health());
            t.put("hashes", s.hashes());
            t.put("polling", s.polling());
            out.add(t);
        }
        return out;
    }

    @Override
    public void close() {
        if (sweeper != null) sweeper.shutdownNow();
        if (dht != null) dht.close();
        races.close();
        downloads.close();
        probes.close();
        polls.close();
    }
}
