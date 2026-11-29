package com.torrentizer.probe;

import com.torrentizer.peer.Bitfield;
import com.torrentizer.peer.PeerConnection;
import com.torrentizer.peer.PeerProbe;
import com.torrentizer.peer.TorrentInfo;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Dials the peers discovered for each hash from virtual threads: handshake, metadata, piece availability. All probes share
 * one connection budget; each hash also has its own smaller limit. Every hash keeps an in-memory record of each peer tried
 * with its result and a growing retry delay; peers that keep failing become DEAD and are never dialed again.
 * Only memory is used here: nothing is persisted.
 */
public final class ProbeEngine implements AutoCloseable {
    public enum PeerState { PENDING, CONNECTING, UNREACHABLE, BAD_HANDSHAKE, BAD_DATA, REACHABLE, SEED, DEAD }

    public record PeerView(String address, PeerState state, int attempts, long nextTryAt, String error) {}

    /** reachable: peers that ever completed a handshake; seeds: peers confirmed complete; tried: peers dialed at least once. */
    public record Snapshot(int known, int tried, int reachable, int seeds, int dead, int inFlight, boolean metadata, long metadataMs) {}

    private static final class Rec {
        final String key;
        final InetSocketAddress addr;
        PeerState state = PeerState.PENDING;
        int attempts, failures, rechecks;
        long nextTryAt;
        boolean reached, seed;
        String error;
        Bitfield pendingBits;

        Rec(String key, InetSocketAddress addr) { this.key = key; this.addr = addr; }

        boolean dialable(long now, boolean needMetadata) {
            if (state == PeerState.CONNECTING || state == PeerState.DEAD || nextTryAt > now) return false;
            return !seed || needMetadata;
        }
    }

    private static final class Hash {
        final String hash;
        final long startedAt;
        volatile int priority;
        final Map<String, Rec> peers = new LinkedHashMap<>();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicBoolean fetching = new AtomicBoolean();
        volatile TorrentInfo info;
        volatile long metadataMs;

        Hash(String hash, long startedAt, int priority) { this.hash = hash; this.startedAt = startedAt; this.priority = priority; }

        int seeds() {
            synchronized (peers) { int n = 0; for (Rec r : peers.values()) if (r.seed) n++; return n; }
        }
    }

    private final Supplier<ProbeSettings> settings;
    private final ProbeListener listener;
    private final LongSupplier clock;
    private final Map<String, Hash> hashes = new ConcurrentHashMap<>();
    private final ConnectionBudget budget;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final byte[] peerId = PeerConnection.newPeerId();
    private ScheduledExecutorService dispatcher;
    private volatile Runnable limitListener = () -> {};

    /** start=false leaves {@link #dispatch()} to be called by hand (tests). */
    public ProbeEngine(Supplier<ProbeSettings> settings, ProbeListener listener, LongSupplier clock, boolean start) {
        this(settings, listener, clock, start, new ConnectionBudget());
    }

    /** The budget is shared with other users of peer connections (the download engine). */
    public ProbeEngine(Supplier<ProbeSettings> settings, ProbeListener listener, LongSupplier clock, boolean start, ConnectionBudget budget) {
        this.budget = budget;
        this.settings = settings;
        this.listener = listener;
        this.clock = clock;
        if (start) {
            dispatcher = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "probe-dispatch");
                t.setDaemon(true);
                return t;
            });
            dispatcher.scheduleWithFixedDelay(() -> {
                try { dispatch(); } catch (RuntimeException e) { System.err.println("probe dispatch failed: " + e); }
            }, 500, 500, TimeUnit.MILLISECONDS);
        }
    }

    /** Starts probing the hash (lowercase hex). Priority (e.g. the scrape count) only decides which hash is probed first. */
    public void register(String hash, int priority) {
        hashes.computeIfAbsent(hash, h -> new Hash(h, clock.getAsLong(), priority)).priority = priority;
    }

    public void setPriority(String hash, int priority) {
        Hash h = hashes.get(hash);
        if (h != null) h.priority = priority;
    }

    /** Adds discovered peers of a registered hash; known peers are ignored. Returns how many were new. */
    public int addPeers(String hash, Collection<InetSocketAddress> peers) {
        Hash h = hashes.get(hash);
        if (h == null) return 0;
        int max = settings.get().maxPeersPerHash(), added = 0;
        synchronized (h.peers) {
            for (InetSocketAddress a : peers) {
                if (h.peers.size() >= max) break;
                if (a == null || a.getPort() <= 0) continue;
                String key = a.getHostString() + ":" + a.getPort();
                if (h.peers.containsKey(key)) continue;
                h.peers.put(key, new Rec(key, a));
                added++;
            }
        }
        return added;
    }

    /** Stops probing the hash and forgets its peers; probes in flight finish and are discarded. */
    public void remove(String hash) {
        hashes.remove(hash);
    }

    public boolean registered(String hash) { return hashes.containsKey(hash); }

    public int inFlight() { return budget.inUse(); }

    public ConnectionBudget budget() { return budget; }

    /** Called when the adaptive connection limit changed. */
    public void onLimitChange(Runnable r) { limitListener = r; }

    /** The verified metadata of the hash, once any peer delivered it. */
    public TorrentInfo info(String hash) {
        Hash h = hashes.get(hash);
        return h == null ? null : h.info;
    }

    public Snapshot snapshot(String hash) {
        Hash h = hashes.get(hash);
        if (h == null) return new Snapshot(0, 0, 0, 0, 0, 0, false, 0);
        int tried = 0, reachable = 0, seeds = 0, dead = 0;
        synchronized (h.peers) {
            for (Rec r : h.peers.values()) {
                if (r.attempts > 0) tried++;
                if (r.reached) reachable++;
                if (r.seed) seeds++;
                if (r.state == PeerState.DEAD) dead++;
            }
            return new Snapshot(h.peers.size(), tried, reachable, seeds, dead, h.inFlight.get(), h.info != null, h.metadataMs);
        }
    }

    /** Peers with the most useful first: seeds, reachable, then the rest. */
    public List<PeerView> peers(String hash, int limit) {
        Hash h = hashes.get(hash);
        if (h == null) return List.of();
        List<Rec> recs;
        synchronized (h.peers) { recs = new ArrayList<>(h.peers.values()); }
        recs.sort(Comparator.<Rec>comparingInt(r -> r.seed ? 0 : r.reached ? 1 : r.attempts > 0 ? 2 : 3).thenComparing(r -> r.key));
        List<PeerView> out = new ArrayList<>();
        for (Rec r : recs) {
            if (out.size() >= limit) break;
            synchronized (h.peers) { out.add(new PeerView(r.key, r.state, r.attempts, r.nextTryAt, r.error)); }
        }
        return out;
    }

    /** Starts every probe that is due and fits in the budgets, highest priority hash first. */
    public void dispatch() {
        ProbeSettings s = settings.get();
        long now = clock.getAsLong();
        if (budget.adjust(now, s.globalConnections())) limitListener.run();
        List<Hash> order = new ArrayList<>(hashes.values());
        order.sort(Comparator.<Hash>comparingInt(h -> -h.priority).thenComparingInt(h -> h.inFlight.get()).thenComparing(h -> h.hash));
        for (Hash h : order) {
            boolean needMetadata = h.info == null;
            if (!needMetadata && h.seeds() >= s.seedTarget()) continue;
            int room = s.hashConnections() - h.inFlight.get();
            if (room <= 0) continue;
            List<Rec> due = new ArrayList<>();
            synchronized (h.peers) {
                for (Rec r : h.peers.values()) {
                    if (due.size() >= room) break;
                    if (r.dialable(now, needMetadata)) due.add(r);
                }
            }
            for (Rec r : due) {
                if (!acquire(s)) return;
                synchronized (h.peers) { r.state = PeerState.CONNECTING; }
                h.inFlight.incrementAndGet();
                boolean wantMetadata = h.info == null && h.fetching.compareAndSet(false, true);
                int known = h.info == null ? -1 : h.info.pieces();
                try {
                    workers.execute(() -> probe(h, r, wantMetadata, known, s));
                } catch (RuntimeException e) { // executor closed
                    h.inFlight.decrementAndGet();
                    budget.release();
                    if (wantMetadata) h.fetching.set(false);
                    return;
                }
            }
        }
    }

    private boolean acquire(ProbeSettings s) {
        return budget.tryAcquire(s.globalConnections());
    }

    private void probe(Hash h, Rec r, boolean wantMetadata, int knownPieces, ProbeSettings s) {
        PeerProbe.Outcome out;
        try {
            out = PeerProbe.run(new PeerProbe.Params(r.addr, h.hash, peerId, knownPieces, wantMetadata, s.connectTimeoutMs(), s.readTimeoutMs(), s.sessionTimeoutMs()));
        } catch (RuntimeException e) {
            out = new PeerProbe.Outcome(PeerProbe.Status.UNREACHABLE, false, null, null, e.toString());
        }
        budget.record(out.status() != PeerProbe.Status.UNREACHABLE);
        TorrentInfo arrived = null;
        long metaMs = 0;
        int newPeers = 0;
        try {
            if (hashes.get(h.hash) != h) return; // removed meanwhile
            long now = clock.getAsLong();
            synchronized (h.peers) {
                apply(h, r, out, s, now);
                if (out.info() != null && h.info == null) {
                    h.info = out.info();
                    h.metadataMs = Math.max(0, now - h.startedAt);
                    arrived = h.info;
                    metaMs = h.metadataMs;
                }
                if (h.info != null) settlePending(h);
            }
            if (!out.pex().isEmpty()) newPeers = addPeers(h.hash, out.pex());
        } finally {
            h.inFlight.decrementAndGet();
            budget.release();
            if (wantMetadata) h.fetching.set(false);
        }
        if (hashes.get(h.hash) != h) return;
        if (newPeers > 0) listener.onPeers(h.hash, out.pex());
        if (arrived != null) listener.onMetadata(h.hash, arrived, metaMs);
        listener.onProbe(h.hash);
    }

    /** Must hold h.peers. */
    private static void apply(Hash h, Rec r, PeerProbe.Outcome out, ProbeSettings s, long now) {
        r.attempts++;
        r.error = out.error();
        switch (out.status()) {
            case UNREACHABLE, BAD_HANDSHAKE, BAD_DATA -> {
                r.failures++;
                r.state = switch (out.status()) {
                    case UNREACHABLE -> PeerState.UNREACHABLE;
                    case BAD_HANDSHAKE -> PeerState.BAD_HANDSHAKE;
                    default -> PeerState.BAD_DATA;
                };
                if (r.failures >= s.maxAttempts()) {
                    r.state = PeerState.DEAD;
                    r.nextTryAt = Long.MAX_VALUE;
                } else r.nextTryAt = now + Backoff.delay(r.failures, s.backoffBaseMs(), s.backoffMaxMs());
            }
            case REACHABLE -> {
                r.failures = 0;
                r.reached = true;
                r.rechecks++;
                if (out.seed()) { r.seed = true; r.pendingBits = null; }
                else if (out.bits() != null) r.pendingBits = out.bits();
                r.state = r.seed ? PeerState.SEED : PeerState.REACHABLE;
                // Seeds are only redialed for metadata; peers still downloading are rechecked rarely, with growing delays.
                r.nextTryAt = r.rechecks >= s.maxAttempts() && !(r.seed && h.info == null) ? Long.MAX_VALUE
                        : now + Backoff.delay(r.rechecks, s.backoffBaseMs() * 5, s.backoffMaxMs());
            }
        }
    }

    /** Bitfields received before the piece count was known are judged now. Must hold h.peers. */
    private static void settlePending(Hash h) {
        for (Rec r : h.peers.values()) {
            if (r.pendingBits == null) continue;
            if (r.pendingBits.complete(h.info.pieces())) {
                r.seed = true;
                r.state = PeerState.SEED;
            }
            r.pendingBits = null;
        }
    }

    @Override
    public void close() {
        if (dispatcher != null) dispatcher.shutdownNow();
        workers.shutdownNow();
        hashes.clear();
    }
}
