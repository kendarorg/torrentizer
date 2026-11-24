package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;

import java.util.*;

/**
 * Decides which blocks to ask which peer for. Pieces are started at random until a few are complete, then the rarest
 * piece among the peer's pieces goes first. When every missing piece has been started the picker enters endgame: blocks
 * that are still outstanding are requested from additional peers, and duplicates are cancelled when one copy arrives.
 * Blocks are assembled in memory; the caller verifies a completed piece and reports the verdict. Thread-safe.
 */
public final class PiecePicker {
    /** Largest number of peers asked for the same block in endgame. */
    private static final int MAX_DUPLICATES = 3;

    public record Block(int piece, int begin, int length) {}

    public enum Result {
        /** The block was stored; the piece is not complete yet. */
        ACCEPTED,
        /** All blocks of the piece are in: verify {@link Received#pieceData()} and call pieceVerified or pieceFailed. */
        PIECE_COMPLETE,
        /** The block was already there. */
        DUPLICATE,
        /** Not a block we are collecting (unknown piece, wrong offset or size). */
        UNEXPECTED
    }

    /** @param contributors peers that sent blocks of the piece; cancel: other peers that were asked for the same block. */
    public record Received(Result result, byte[] pieceData, Set<Object> contributors, List<Object> cancel) {}

    private static final Received NOTHING_UNEXPECTED = new Received(Result.UNEXPECTED, null, Set.of(), List.of());
    private static final Received NOTHING_DUPLICATE = new Received(Result.DUPLICATE, null, Set.of(), List.of());

    private static final class Active {
        final int piece, size, blocks;
        final byte[] data;
        final boolean[] got;
        final List<Set<Object>> requested = new ArrayList<>();
        final Set<Object> contributors = new LinkedHashSet<>();
        int gotCount;

        Active(int piece, int size, int blockSize) {
            this.piece = piece;
            this.size = size;
            this.blocks = (size + blockSize - 1) / blockSize;
            this.data = new byte[size];
            this.got = new boolean[blocks];
            for (int i = 0; i < blocks; i++) requested.add(new HashSet<>());
        }

        boolean complete() { return gotCount == blocks; }
    }

    private final FileMap map;
    private final int pieces, blockSize, randomStart;
    private final boolean[] have;
    private final int[] availability;
    private final Map<Integer, Active> active = new LinkedHashMap<>();
    private final Random random;
    private int haveCount;

    public PiecePicker(FileMap map, int blockSize, int randomStart, Random random) {
        this.map = map;
        this.pieces = map.pieces();
        this.blockSize = blockSize;
        this.randomStart = randomStart;
        this.random = random;
        this.have = new boolean[pieces];
        this.availability = new int[pieces];
    }

    // ---- what we have

    public synchronized void markHave(int piece) {
        if (!have[piece]) {
            have[piece] = true;
            haveCount++;
            active.remove(piece);
        }
    }

    public synchronized boolean has(int piece) { return have[piece]; }

    public synchronized int haveCount() { return haveCount; }

    public synchronized boolean complete() { return haveCount == pieces; }

    public synchronized Bitfield haveBits() {
        Bitfield b = Bitfield.empty(pieces);
        for (int i = 0; i < pieces; i++) if (have[i]) b.set(i);
        return b;
    }

    /** True once every missing piece has been started, so remaining blocks may be requested twice. */
    public synchronized boolean endgame() { return haveCount < pieces && haveCount + active.size() == pieces; }

    // ---- what peers have

    public synchronized void addPeer(Bitfield bits) {
        for (int i = 0; i < pieces; i++) if (bits.has(i)) availability[i]++;
    }

    /** Must be given the same bits that were added, plus any have messages applied since. */
    public synchronized void removePeer(Bitfield bits) {
        for (int i = 0; i < pieces; i++) if (bits.has(i) && availability[i] > 0) availability[i]--;
    }

    public synchronized void peerHas(int piece) {
        if (piece >= 0 && piece < pieces) availability[piece]++;
    }

    public synchronized int availability(int piece) { return availability[piece]; }

    /** True if the peer has a piece we still lack. */
    public synchronized boolean wants(Bitfield peerBits) {
        for (int i = 0; i < pieces; i++) if (!have[i] && peerBits.has(i)) return true;
        return false;
    }

    // ---- requests

    /** Up to {@code max} blocks this peer is asked for; they are recorded as outstanding for the peer. */
    public synchronized List<Block> pick(Bitfield peerBits, Object peer, int max) {
        List<Block> out = new ArrayList<>();
        for (Active a : active.values()) {
            if (out.size() >= max) return out;
            if (peerBits.has(a.piece) && !a.complete()) take(a, peer, max, out, false);
        }
        while (out.size() < max) {
            int p = nextPiece(peerBits);
            if (p < 0) break;
            Active a = new Active(p, map.pieceSize(p), blockSize);
            active.put(p, a);
            take(a, peer, max, out, false);
        }
        if (out.size() < max && endgame()) {
            for (Active a : active.values()) {
                if (out.size() >= max) break;
                if (peerBits.has(a.piece) && !a.complete()) take(a, peer, max, out, true);
            }
        }
        return out;
    }

    private void take(Active a, Object peer, int max, List<Block> out, boolean duplicates) {
        for (int b = 0; b < a.blocks && out.size() < max; b++) {
            if (a.got[b]) continue;
            Set<Object> r = a.requested.get(b);
            if (r.contains(peer)) continue;
            if (duplicates ? r.size() >= MAX_DUPLICATES : !r.isEmpty()) continue;
            r.add(peer);
            out.add(new Block(a.piece, b * blockSize, Math.min(blockSize, a.size - b * blockSize)));
        }
    }

    private int nextPiece(Bitfield peerBits) {
        boolean random0 = haveCount + active.size() < randomStart;
        int best = -1, ties = 0;
        for (int i = 0; i < pieces; i++) {
            if (have[i] || active.containsKey(i) || !peerBits.has(i)) continue;
            if (random0) { // reservoir sample: every candidate equally likely
                if (random.nextInt(++ties) == 0) best = i;
            } else if (best < 0 || availability[i] < availability[best]) {
                best = i;
                ties = 1;
            } else if (availability[i] == availability[best] && random.nextInt(++ties) == 0) best = i;
        }
        return best;
    }

    /** Gives back a request that will not be answered (choke, reject, timeout, disconnect). */
    public synchronized void release(Object peer, Block b) {
        Active a = active.get(b.piece());
        if (a != null && b.begin() % blockSize == 0) a.requested.get(b.begin() / blockSize).remove(peer);
    }

    /** Gives back everything the peer was asked for. */
    public synchronized void releaseAll(Object peer) {
        for (Active a : active.values()) for (Set<Object> r : a.requested) r.remove(peer);
    }

    // ---- data

    public synchronized Received received(Object peer, int piece, int begin, byte[] data) {
        Active a = active.get(piece);
        if (a == null || begin < 0 || begin % blockSize != 0) return NOTHING_UNEXPECTED;
        int b = begin / blockSize;
        if (b >= a.blocks || data.length != Math.min(blockSize, a.size - begin)) return NOTHING_UNEXPECTED;
        if (a.got[b]) {
            a.requested.get(b).remove(peer);
            return NOTHING_DUPLICATE;
        }
        System.arraycopy(data, 0, a.data, begin, data.length);
        a.got[b] = true;
        a.gotCount++;
        a.contributors.add(peer);
        List<Object> cancel = new ArrayList<>(a.requested.get(b));
        cancel.remove(peer);
        a.requested.get(b).clear();
        if (!a.complete()) return new Received(Result.ACCEPTED, null, Set.of(), cancel);
        return new Received(Result.PIECE_COMPLETE, a.data, new LinkedHashSet<>(a.contributors), cancel);
    }

    public synchronized void pieceVerified(int piece) { markHave(piece); }

    /** The piece did not match its hash: forget its data so it is fetched again. */
    public synchronized void pieceFailed(int piece) { active.remove(piece); }
}
