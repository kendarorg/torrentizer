package com.torrentizer.download;

import com.torrentizer.peer.PeerConnection;
import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.probe.ConnectionBudget;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Runs the downloads. All of them share the global rate limiters and the connection budget (the same one the probe
 * engine uses), and one platform thread drives dialing, choking, timeouts and persistence; the network work itself
 * runs on virtual threads inside each {@link Download}.
 */
public final class DownloadEngine implements AutoCloseable {
    private final Supplier<DownloadSettings> settings;
    private final IntSupplier globalConnections;
    private final ConnectionBudget budget;
    private final ProgressStore progress;
    private final DownloadListener listener;
    private final LongSupplier clock;
    private final Random random;
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    private final RateLimiter globalDown = new RateLimiter(0), globalUp = new RateLimiter(0);
    private final byte[] peerId = PeerConnection.newPeerId();
    private ScheduledExecutorService scheduler;
    private long lastRechokeAt, appliedDown, appliedUp;

    /** start=false leaves {@link #dispatch()} and {@link #tick()} to be called by hand (tests). */
    public DownloadEngine(Supplier<DownloadSettings> settings, IntSupplier globalConnections, ConnectionBudget budget, ProgressStore progress,
                          DownloadListener listener, LongSupplier clock, Random random, boolean start) {
        this.settings = settings;
        this.globalConnections = globalConnections;
        this.budget = budget;
        this.progress = progress;
        this.listener = listener;
        this.clock = clock;
        this.random = random;
        if (start) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "download-dispatch");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try { dispatch(); tick(); } catch (RuntimeException e) { System.err.println("download dispatch failed: " + e); }
            }, 500, 500, TimeUnit.MILLISECONDS);
        }
    }

    /** Global limits across all downloads: the hooks for throttling. The settings set them when they change; milestone 5 can also set them directly. */
    public RateLimiter globalDownloadLimiter() { return globalDown; }

    public RateLimiter globalUploadLimiter() { return globalUp; }

    /**
     * Starts (or returns the running) download of a torrent whose metadata is known, into {@code root} (the configured
     * download directory when null), restoring persisted progress first. Call from a platform thread.
     */
    public Download start(String hash, TorrentInfo info, Path root, Collection<InetSocketAddress> peers) {
        Download existing = downloads.get(hash);
        if (existing != null && existing.state() == Download.State.RUNNING) {
            existing.addPeers(peers);
            return existing;
        }
        Path dir = root != null ? root : Path.of(settings.get().downloadDir());
        Download d = new Download(hash, info, dir, settings, progress, listener, globalDown, globalUp, peerId, clock, random);
        downloads.put(hash, d);
        d.resume();
        d.addPeers(peers);
        return d;
    }

    public Download get(String hash) { return downloads.get(hash); }

    public List<Download> all() { return List.copyOf(downloads.values()); }

    /** Stops and forgets the download; its data and saved progress are deleted only if asked. */
    public boolean cancel(String hash, boolean deleteData) {
        Download d = downloads.remove(hash);
        if (d == null) return false;
        d.cancel(deleteData);
        return true;
    }

    /** Dials the peers that are due for every running download, within the shared connection budget. */
    public void dispatch() {
        DownloadSettings s = settings.get();
        if (s.maxDownloadBps() != appliedDown) globalDown.setRate(appliedDown = s.maxDownloadBps());
        if (s.maxUploadBps() != appliedUp) globalUp.setRate(appliedUp = s.maxUploadBps());
        List<Download> order = downloads.values().stream().filter(d -> d.state() == Download.State.RUNNING)
                .sorted(java.util.Comparator.comparingInt(Download::peerCount)).toList();
        for (Download d : order) d.dispatch(budget, globalConnections.getAsInt());
    }

    /** Housekeeping of every running download; chokes are re-evaluated every ten seconds. */
    public void tick() {
        long now = clock.getAsLong();
        boolean rechoke = now - lastRechokeAt >= 10_000;
        if (rechoke) lastRechokeAt = now;
        for (Download d : downloads.values()) {
            d.tick();
            if (rechoke) d.rechoke();
        }
    }

    @Override
    public void close() {
        if (scheduler != null) scheduler.shutdownNow();
        for (Download d : downloads.values()) d.close();
        downloads.clear();
    }
}
