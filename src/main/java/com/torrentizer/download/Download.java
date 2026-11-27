package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;
import com.torrentizer.peer.HolePunch;
import com.torrentizer.peer.Message;
import com.torrentizer.peer.PeerConnection;
import com.torrentizer.peer.Pex;
import com.torrentizer.tracker.Bencode;
import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.probe.Backoff;
import com.torrentizer.probe.ConnectionBudget;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * One torrent being downloaded: peer sessions on virtual threads, block requests from the {@link PiecePicker}, hash
 * verification, writing into the target files, uploads to the connected peers and periodic persistence of progress.
 * Peer connections come from {@link #dispatch} (dialed here, under the shared connection budget) or from {@link #adopt}
 * (a connection some other part of the application already opened). The engine calls {@link #tick} every few seconds.
 */
public final class Download implements AutoCloseable {
    public enum State { RUNNING, COMPLETE, CANCELLED, FAILED }

    public record Progress(State state, int pieces, int verified, long totalBytes, long verifiedBytes, long downloaded, long uploaded,
                           int peers, int banned, String error) {}

    private static final int MAX_REQUEST = 32768;
    private static final long KEEPALIVE_MS = 45_000;
    private static final int MAX_DIAL_FAILURES = 5;

    private static final class Known {
        final InetSocketAddress addr;
        int failures;
        long nextTryAt;
        boolean active;

        Known(InetSocketAddress addr) { this.addr = addr; }
    }

    private final class Peer {
        final String key;
        final PeerConnection conn;
        volatile Bitfield bits = Bitfield.empty(pieces);
        volatile boolean choking = true;       // the peer chokes us
        volatile boolean interested;            // we are interested in the peer
        volatile boolean peerInterested;        // the peer is interested in us
        volatile boolean weChoke = true;        // we choke the peer
        final Set<PiecePicker.Block> outstanding = ConcurrentHashMap.newKeySet();
        volatile long lastProgressAt, lastSendAt;
        final AtomicLong windowBytes = new AtomicLong();
        volatile int holepunchId;               // the peer's extension id for ut_holepunch (0 = unsupported)

        Peer(String key, PeerConnection conn, long now) {
            this.key = key;
            this.conn = conn;
            this.lastProgressAt = now;
            this.lastSendAt = now;
        }

        void send(int id, byte[] payload) throws IOException {
            conn.send(id, payload);
            lastSendAt = clock.getAsLong();
        }
    }

    private final String hash;
    private final TorrentInfo info;
    private final int pieces;
    private final Supplier<DownloadSettings> settings;
    private final DownloadListener listener;
    private final ProgressStore progress;
    private final LongSupplier clock;
    private final PieceStorage storage;
    private final PiecePicker picker;
    private final byte[] peerId;
    private final RateLimiter down = new RateLimiter(0), up = new RateLimiter(0);
    private final RateLimiter globalDown, globalUp;
    private final Map<String, Known> known = new LinkedHashMap<>();
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final Map<String, Integer> strikes = new ConcurrentHashMap<>();
    private final Set<String> banned = ConcurrentHashMap.newKeySet();
    /** Which connected peer told us about an address (ut_pex): the relay to ask for a hole punch when dialing it fails. */
    private final Map<String, String> introducers = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > 2000; }
    };
    /** Addresses a PEX sender explicitly flagged as having no uTP: a hole punch toward them cannot work. */
    private final Set<String> noUtp = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 2000; }
    });
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Random random;
    private final Object lock = new Object();
    private volatile State state = State.RUNNING;
    private volatile String error;
    private volatile long verifiedBytes;
    private volatile boolean dirty;
    private volatile long lastPersistAt;
    private int dialing;
    private final long startedAt;
    private long sampleAt, sampleBytes;
    private volatile double speed;
    private volatile long lastDataAt;

    public Download(String hash, TorrentInfo info, Path root, Supplier<DownloadSettings> settings, ProgressStore progress, DownloadListener listener,
                    RateLimiter globalDown, RateLimiter globalUp, byte[] peerId, LongSupplier clock, Random random) {
        this.hash = hash;
        this.info = info;
        this.pieces = info.pieces();
        this.settings = settings;
        this.progress = progress;
        this.listener = listener;
        this.globalDown = globalDown;
        this.globalUp = globalUp;
        this.peerId = peerId;
        this.clock = clock;
        this.random = random;
        this.storage = new PieceStorage(info, root);
        DownloadSettings s = settings.get();
        this.picker = new PiecePicker(storage.map(), s.blockSize(), s.randomStartPieces(), random);
        this.lastPersistAt = clock.getAsLong();
        this.startedAt = this.sampleAt = this.lastDataAt = lastPersistAt;
    }

    public String hash() { return hash; }

    public State state() { return state; }

    public PiecePicker picker() { return picker; }

    public PieceStorage storage() { return storage; }

    /** Per-download limits: the hooks for priority and throttling between downloads. */
    public RateLimiter downloadLimiter() { return down; }

    public RateLimiter uploadLimiter() { return up; }

    public Set<String> banned() { return Set.copyOf(banned); }

    public int peerCount() { return peers.size(); }

    public long startedAt() { return startedAt; }

    /** Smoothed download speed in bytes per second, sampled by {@link #tick()}. */
    public double speedBps() { return state == State.RUNNING ? speed : 0; }

    /** When bytes last arrived (the start time before any did): the stall watchdog's clock. */
    public long lastDataAt() { return lastDataAt; }

    /** Caps this download's rate (0 = unlimited): the priority and throttling hook of the race. */
    public void setRateLimit(long bytesPerSec) { down.setRate(bytesPerSec); }

    public long rateLimit() { return down.rate(); }

    public Progress progress() {
        return new Progress(state, pieces, picker.haveCount(), info.totalSize(), verifiedBytes, down.total(), up.total(), peers.size(), banned.size(), error);
    }

    // ---- resume

    /**
     * Restores the persisted progress: every persisted piece is read back from disk and checked again (unless
     * verifyOnResume is off), so missing or damaged files only cost those pieces. Call once before dispatching, from
     * a platform thread (it reads the database).
     */
    public void resume() {
        try {
            storage.prepare();
        } catch (IOException e) {
            fail("cannot create files: " + e.getMessage());
            return;
        }
        byte[] saved = progress.load(hash);
        if (saved != null) {
            Bitfield b = Bitfield.ofPayload(saved);
            boolean verify = settings.get().verifyOnResume();
            for (int i = 0; i < pieces; i++) {
                if (!b.has(i)) continue;
                if (verify && !storage.verifyOnDisk(i)) continue;
                picker.markHave(i);
                verifiedBytes += storage.map().pieceSize(i);
            }
        }
        if (picker.complete()) finish();
    }

    // ---- peers

    /** Remembers addresses to dial; banned and known ones are ignored. Returns how many were new. */
    public int addPeers(Collection<InetSocketAddress> addrs) {
        int added = 0;
        synchronized (lock) {
            for (InetSocketAddress a : addrs) {
                if (a == null || a.getPort() <= 0) continue;
                String key = key(a);
                if (banned.contains(key) || known.containsKey(key)) continue;
                known.put(key, new Known(a));
                added++;
            }
        }
        return added;
    }

    private static String key(InetSocketAddress a) { return a.getHostString() + ":" + a.getPort(); }

    /** Dials known peers that are due, up to the per-download peer limit and the shared connection budget. */
    public void dispatch(ConnectionBudget budget, int globalLimit) {
        if (state != State.RUNNING) return;
        DownloadSettings s = settings.get();
        long now = clock.getAsLong();
        List<Known> due = new ArrayList<>();
        synchronized (lock) {
            int room = s.maxPeers() - peers.size() - dialing;
            for (Known k : known.values()) {
                if (room <= 0) break;
                if (k.active || k.failures >= MAX_DIAL_FAILURES || k.nextTryAt > now || banned.contains(key(k.addr))) continue;
                k.active = true;
                dialing++;
                room--;
                due.add(k);
            }
        }
        for (int i = 0; i < due.size(); i++) {
            Known k = due.get(i);
            if (!budget.tryAcquire(globalLimit)) {
                for (int j = i; j < due.size(); j++) undial(due.get(j), false);
                return;
            }
            try {
                workers.execute(() -> {
                    try {
                        dial(k, s, budget);
                    } finally {
                        budget.release();
                    }
                });
            } catch (RuntimeException e) { // closed
                budget.release();
                undial(k, false);
            }
        }
    }

    /** A dial that did not happen (no budget) leaves the peer due; a failed one backs off. */
    private void undial(Known k, boolean failed) {
        synchronized (lock) {
            dialing--;
            k.active = false;
            if (failed) {
                k.failures++;
                k.nextTryAt = clock.getAsLong() + Backoff.delay(k.failures, 15_000, 10 * 60_000);
            }
        }
    }

    private void dial(Known k, DownloadSettings s, ConnectionBudget budget) {
        PeerConnection conn = null;
        try {
            conn = PeerConnection.open(k.addr, HexFormat.of().parseHex(hash), peerId, s.connectTimeoutMs(), s.idleTimeoutMs());
        } catch (IOException | RuntimeException e) {
            budget.record(e instanceof PeerConnection.HandshakeException);
            undial(k, true);
            if (!(e instanceof PeerConnection.HandshakeException)) requestHolePunch(k.addr);
            return;
        }
        budget.record(true);
        synchronized (lock) { dialing--; }
        try {
            session(conn, key(k.addr));
            synchronized (lock) { k.failures = 0; }
        } finally {
            synchronized (lock) {
                k.active = false;
                k.nextTryAt = clock.getAsLong() + 15_000;
            }
        }
    }

    /** Runs a session over a connection opened elsewhere (a probe connection that turned out useful). Ends when it closes. */
    public void adopt(PeerConnection conn) {
        try {
            workers.execute(() -> session(conn, conn.address().getHostString() + ":" + conn.address().getPort()));
        } catch (RuntimeException e) {
            conn.close();
        }
    }

    private void session(PeerConnection conn, String key) {
        Peer p = new Peer(key, conn, clock.getAsLong());
        if (state != State.RUNNING || banned.contains(key) || peers.putIfAbsent(key, p) != null) {
            conn.close();
            return;
        }
        try {
            conn.setReadTimeout(settings.get().idleTimeoutMs());
            sendExtendedHandshake(p);
            sendOurBits(p);
            while (state == State.RUNNING && peers.get(key) == p) handle(p, conn.read());
        } catch (SocketTimeoutException e) {
            // silent for the idle timeout
        } catch (IOException | RuntimeException e) {
            // peer hung up or misbehaved
        } finally {
            peers.remove(key, p);
            picker.removePeer(p.bits);
            picker.releaseAll(key);
            conn.close();
        }
    }

    /** Tells the peer we understand ut_pex (so that it sends us the peers it knows; we never send any ourselves) and, with uTP on, ut_holepunch. */
    private void sendExtendedHandshake(Peer p) throws IOException {
        if (!p.conn.supportsExtensions()) return;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(Pex.NAME, Pex.OUR_ID);
        if (PeerConnection.utpEnabled()) m.put(HolePunch.NAME, HolePunch.OUR_ID);
        p.conn.sendExtended(0, Bencode.encode(Map.of("m", m, "v", "Torrentizer")));
        p.lastSendAt = clock.getAsLong();
    }

    private void onExtended(Peer p, byte[] pl) {
        if (pl.length < 2) return;
        byte[] body = Arrays.copyOfRange(pl, 1, pl.length);
        try {
            if (pl[0] == 0) {
                if (Bencode.decode(body) instanceof Map<?, ?> hm && hm.get("m") instanceof Map<?, ?> mm) {
                    p.holepunchId = (int) Bencode.num(mm.get(HolePunch.NAME), 0);
                }
            } else if (pl[0] == Pex.OUR_ID) {
                List<Pex.Entry> entries = Pex.parseEntries(body);
                List<InetSocketAddress> found = new ArrayList<>();
                synchronized (introducers) {
                    for (Pex.Entry e : entries) {
                        found.add(e.addr());
                        introducers.put(key(e.addr()), p.key);
                        if (e.mayHaveUtp()) noUtp.remove(key(e.addr())); else noUtp.add(key(e.addr()));
                    }
                }
                if (!found.isEmpty() && addPeers(found) > 0) listener.onPeers(hash, found);
            } else if (pl[0] == HolePunch.OUR_ID && PeerConnection.utpEnabled()) {
                onHolePunch(p, HolePunch.parse(body));
            }
        } catch (IOException | RuntimeException ignored) { /* garbage extension messages are ignored */ }
    }

    // ---- hole punching (BEP 55)

    /** A peer we cannot reach but whose introducer is connected over uTP and supports ut_holepunch: asks it for a rendezvous. */
    private void requestHolePunch(InetSocketAddress target) {
        if (!PeerConnection.utpEnabled() || state != State.RUNNING) return;
        String via;
        synchronized (introducers) { via = noUtp.contains(key(target)) ? null : introducers.get(key(target)); }
        Peer relay = via == null ? null : peers.get(via);
        if (relay == null || !relay.conn.isUtp() || relay.holepunchId <= 0) return;
        try {
            relay.conn.sendExtended(relay.holepunchId, HolePunch.encode(HolePunch.RENDEZVOUS, target, 0));
            relay.lastSendAt = clock.getAsLong();
        } catch (IOException e) {
            relay.conn.close();
        }
    }

    private void onHolePunch(Peer p, HolePunch.Msg m) throws IOException {
        switch (m.type()) {
            case HolePunch.CONNECT -> holePunchConnect(m.addr());
            case HolePunch.RENDEZVOUS -> {
                // we do not act as a relay
                if (p.holepunchId > 0) p.conn.sendExtended(p.holepunchId, HolePunch.encode(HolePunch.ERROR, m.addr(), HolePunch.ERR_NO_SUPPORT));
            }
            default -> { /* error: the relay could not introduce us; the normal dial backoff continues */ }
        }
    }

    /** The relay told us the other side is about to dial us: dial it too, over uTP, from the same UDP port. */
    private void holePunchConnect(InetSocketAddress addr) {
        String k = key(addr);
        if (state != State.RUNNING || banned.contains(k) || peers.containsKey(k)) return;
        DownloadSettings s = settings.get();
        try {
            workers.execute(() -> {
                try {
                    PeerConnection conn = PeerConnection.openUtp(addr, HexFormat.of().parseHex(hash), peerId, s.connectTimeoutMs(), s.idleTimeoutMs());
                    session(conn, k);
                } catch (IOException | RuntimeException e) {
                    // the punch did not work; the peer stays in the normal dial rotation
                }
            });
        } catch (RuntimeException ignored) { /* closed */ }
    }

    private void sendOurBits(Peer p) throws IOException {
        int have = picker.haveCount();
        if (p.conn.supportsFast() && have == pieces) p.send(Message.HAVE_ALL, new byte[0]);
        else if (p.conn.supportsFast() && have == 0) p.send(Message.HAVE_NONE, new byte[0]);
        else if (have > 0) p.send(Message.BITFIELD, picker.haveBits().toPayload());
    }

    private void handle(Peer p, Message m) throws IOException {
        byte[] pl = m.payload();
        switch (m.id()) {
            case Message.CHOKE -> {
                p.choking = true;
                for (PiecePicker.Block b : p.outstanding) picker.release(p.key, b);
                p.outstanding.clear();
            }
            case Message.UNCHOKE -> { p.choking = false; fill(p); }
            case Message.INTERESTED -> p.peerInterested = true;
            case Message.NOT_INTERESTED -> p.peerInterested = false;
            case Message.HAVE -> {
                int i = Message.intAt(pl, 0);
                if (i >= 0 && i < pieces && !p.bits.has(i)) {
                    p.bits.set(i);
                    picker.peerHas(i);
                    fill(p);
                }
            }
            case Message.BITFIELD -> setBits(p, pl, false);
            case Message.HAVE_ALL -> setBits(p, null, true);
            case Message.HAVE_NONE -> setBits(p, null, false);
            case Message.REQUEST -> serve(p, pl);
            case Message.PIECE -> onPiece(p, pl);
            case Message.EXTENDED -> onExtended(p, pl);
            case Message.REJECT -> {
                PiecePicker.Block b = new PiecePicker.Block(Message.intAt(pl, 0), Message.intAt(pl, 4), Message.intAt(pl, 8));
                if (p.outstanding.remove(b)) picker.release(p.key, b);
            }
            default -> { /* keep-alive, cancel, extension and fast-extension hints: nothing to do */ }
        }
    }

    private void setBits(Peer p, byte[] payload, boolean all) throws IOException {
        picker.removePeer(p.bits);
        Bitfield nb = Bitfield.empty(pieces);
        if (all) nb = Bitfield.full(pieces);
        else if (payload != null) {
            Bitfield raw = Bitfield.ofPayload(payload);
            for (int i = 0; i < pieces; i++) if (raw.has(i)) nb.set(i);
        }
        p.bits = nb;
        picker.addPeer(nb);
        fill(p);
    }

    /** Asks the peer for as many blocks as the per-peer limit allows, and tells it whether we are interested. */
    private void fill(Peer p) throws IOException {
        if (state != State.RUNNING) return;
        synchronized (p) {
            boolean wants = picker.wants(p.bits);
            if (wants && !p.interested) {
                p.interested = true;
                p.send(Message.INTERESTED, new byte[0]);
            }
            if (p.choking || !p.interested) return;
            int need = settings.get().peerRequests() - p.outstanding.size();
            List<PiecePicker.Block> blocks = need > 0 ? picker.pick(p.bits, p.key, need) : List.of();
            for (PiecePicker.Block b : blocks) {
                p.outstanding.add(b);
                p.send(Message.REQUEST, Message.block(b.piece(), b.begin(), b.length()));
            }
            if (!wants && p.interested && p.outstanding.isEmpty()) {
                p.interested = false;
                p.send(Message.NOT_INTERESTED, new byte[0]);
            }
        }
    }

    private void onPiece(Peer p, byte[] pl) throws IOException {
        int piece = Message.intAt(pl, 0), begin = Message.intAt(pl, 4);
        if (pl.length < 8) return;
        byte[] data = Arrays.copyOfRange(pl, 8, pl.length);
        p.outstanding.remove(new PiecePicker.Block(piece, begin, data.length));
        down.acquire(data.length);
        globalDown.acquire(data.length);
        p.lastProgressAt = clock.getAsLong();
        p.windowBytes.addAndGet(data.length);
        PiecePicker.Received r = picker.received(p.key, piece, begin, data);
        for (Object other : r.cancel()) {
            Peer o = peers.get((String) other);
            if (o == null) continue;
            PiecePicker.Block b = new PiecePicker.Block(piece, begin, data.length);
            if (o.outstanding.remove(b)) {
                try { o.send(Message.CANCEL, Message.block(piece, begin, data.length)); } catch (IOException e) { o.conn.close(); }
            }
        }
        if (r.result() == PiecePicker.Result.PIECE_COMPLETE) completePiece(piece, r);
        fill(p);
    }

    private void completePiece(int piece, PiecePicker.Received r) {
        if (!storage.matches(piece, r.pieceData())) {
            picker.pieceFailed(piece);
            for (Object o : r.contributors()) strike((String) o);
            return;
        }
        try {
            storage.write(piece, 0, r.pieceData());
        } catch (IOException e) {
            picker.pieceFailed(piece);
            fail("cannot write " + e.getMessage());
            return;
        }
        picker.pieceVerified(piece);
        for (Object o : r.contributors()) strikes.computeIfPresent((String) o, (k, v) -> v > 1 ? v - 1 : null);
        verifiedBytes += r.pieceData().length;
        dirty = true;
        for (Peer q : peers.values()) {
            if (q.bits.has(piece)) continue;
            try { q.send(Message.HAVE, Message.ints(piece)); } catch (IOException e) { q.conn.close(); }
        }
        listener.onPiece(hash, picker.haveCount(), pieces);
        if (picker.complete()) finish();
    }

    private void strike(String key) {
        int n = strikes.merge(key, 1, Integer::sum);
        if (n < settings.get().banThreshold() || !banned.add(key)) return;
        Peer p = peers.get(key);
        if (p != null) p.conn.close();
        listener.onBan(hash, key);
    }

    // ---- uploading

    private void serve(Peer p, byte[] pl) throws IOException {
        int piece = Message.intAt(pl, 0), begin = Message.intAt(pl, 4), len = Message.intAt(pl, 8);
        boolean ok = !p.weChoke && pl.length >= 12 && len > 0 && len <= MAX_REQUEST && piece >= 0 && piece < pieces && picker.has(piece)
                && begin >= 0 && (long) begin + len <= storage.map().pieceSize(piece);
        if (!ok) {
            if (p.conn.supportsFast() && pl.length >= 12) p.send(Message.REJECT, Arrays.copyOf(pl, 12));
            return;
        }
        byte[] data;
        try {
            data = storage.read(piece, begin, len);
        } catch (IOException e) {
            if (p.conn.supportsFast()) p.send(Message.REJECT, Arrays.copyOf(pl, 12));
            return;
        }
        up.acquire(len);
        globalUp.acquire(len);
        p.send(Message.PIECE, Message.pieceData(piece, begin, data));
    }

    /**
     * Chooses who may download from us: the interested peers that gave us the most in the last interval, plus one
     * optimistic pick that rotates. Everyone else is choked.
     */
    public void rechoke() {
        if (state != State.RUNNING) return;
        int slots = settings.get().uploadSlots();
        List<Peer> candidates = new ArrayList<>();
        for (Peer p : peers.values()) if (p.peerInterested) candidates.add(p);
        candidates.sort(Comparator.<Peer>comparingLong(p -> -p.windowBytes.get()).thenComparing(p -> p.key));
        Set<Peer> open = new HashSet<>();
        for (int i = 0; i < Math.min(slots, candidates.size()); i++) open.add(candidates.get(i));
        if (slots > 0 && candidates.size() > open.size() && open.size() == slots) { // trade the last regular slot for a random one
            List<Peer> rest = candidates.subList(slots, candidates.size());
            Peer o = rest.get(random.nextInt(rest.size()));
            open.remove(candidates.get(slots - 1));
            open.add(o);
        }
        for (Peer p : peers.values()) {
            boolean unchoke = open.contains(p);
            try {
                if (unchoke && p.weChoke) { p.weChoke = false; p.send(Message.UNCHOKE, new byte[0]); }
                else if (!unchoke && !p.weChoke) { p.weChoke = true; p.send(Message.CHOKE, new byte[0]); }
            } catch (IOException e) {
                p.conn.close();
            }
            p.windowBytes.set(0);
        }
    }

    // ---- housekeeping

    /** Periodic work: drop peers that sit on requests, keep connections alive, refill requests, save progress. */
    public void tick() {
        if (state != State.RUNNING) return;
        DownloadSettings s = settings.get();
        long now = clock.getAsLong();
        if (now - sampleAt >= 1000) {
            long bytes = down.total();
            double inst = (bytes - sampleBytes) * 1000.0 / (now - sampleAt);
            speed = speed == 0 ? inst : 0.5 * speed + 0.5 * inst;
            if (bytes > sampleBytes) lastDataAt = now;
            sampleAt = now;
            sampleBytes = bytes;
        }
        for (Peer p : peers.values()) {
            if (!p.outstanding.isEmpty() && now - p.lastProgressAt > s.requestTimeoutMs()) {
                p.conn.close(); // its blocks go back to the picker when the session ends
                continue;
            }
            try {
                if (now - p.lastSendAt > KEEPALIVE_MS) { p.conn.sendKeepAlive(); p.lastSendAt = now; }
                fill(p);
            } catch (IOException e) {
                p.conn.close();
            }
        }
        if (dirty && now - lastPersistAt >= s.persistIntervalSec() * 1000L) persist();
    }

    /** Queues the verified pieces for storage. */
    public void persist() {
        lastPersistAt = clock.getAsLong();
        dirty = false;
        progress.save(hash, picker.haveBits().toPayload());
    }

    private void finish() {
        synchronized (lock) {
            if (state != State.RUNNING) return;
            state = State.COMPLETE;
        }
        persist();
        closePeers();
        storage.close();
        listener.onComplete(hash);
    }

    private void fail(String reason) {
        synchronized (lock) {
            if (state != State.RUNNING) return;
            error = reason;
            state = State.FAILED;
        }
        closePeers();
        storage.close();
        listener.onFailed(hash, reason);
    }

    private void closePeers() {
        for (Peer p : peers.values()) p.conn.close();
    }

    /** Stops the download. The data is deleted if asked (with its saved progress), otherwise kept for a later resume. */
    public void cancel(boolean deleteData) {
        synchronized (lock) {
            if (state == State.RUNNING) state = State.CANCELLED;
        }
        closePeers();
        workers.shutdownNow();
        try { workers.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (deleteData) {
            storage.delete();
            progress.delete(hash);
        } else {
            if (dirty) persist();
            storage.close();
        }
    }

    /** Stops the connections but keeps files and progress (shutdown). */
    @Override
    public void close() {
        boolean running;
        synchronized (lock) {
            running = state == State.RUNNING;
            if (running) state = State.CANCELLED;
        }
        closePeers();
        workers.shutdownNow();
        if (running && dirty) persist();
        storage.close();
    }
}
