package com.torrentizer.download;

import com.torrentizer.peer.Bitfield;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PiecePickerTest {
    private static final int PL = 16384;

    private static PiecePicker picker(int pieces, int blockSize, int randomStart, long seed) {
        return new PiecePicker(new FileMap(new long[]{(long) pieces * PL}, PL), blockSize, randomStart, new Random(seed));
    }

    private static Bitfield bits(int pieces, int... have) {
        Bitfield b = Bitfield.empty(pieces);
        for (int h : have) b.set(h);
        return b;
    }

    @Test void rarestPieceFirstAfterTheRandomStart() {
        PiecePicker p = picker(5, PL, 0, 1);
        Bitfield a = bits(5, 0, 1, 2, 3, 4), b = bits(5, 0, 1, 2), c = bits(5, 0, 1);
        p.addPeer(a); p.addPeer(b); p.addPeer(c); // availability 3,3,2,1,1
        List<PiecePicker.Block> got = p.pick(a, "A", 5);
        assertEquals(5, got.size());
        assertEquals(Set.of(3, 4), Set.of(got.get(0).piece(), got.get(1).piece()));
        assertEquals(2, got.get(2).piece());
        assertEquals(Set.of(0, 1), Set.of(got.get(3).piece(), got.get(4).piece()));
    }

    @Test void onlyPiecesThePeerHasAreRequested() {
        PiecePicker p = picker(5, PL, 0, 1);
        Bitfield b = bits(5, 1, 3);
        p.addPeer(b);
        assertEquals(Set.of(1, 3), p.pick(b, "B", 10).stream().map(PiecePicker.Block::piece).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void startIsRandomUntilEnoughPiecesAreComplete() {
        Set<Integer> firsts = new HashSet<>();
        for (long seed = 0; seed < 30; seed++) {
            PiecePicker p = picker(10, PL, 4, seed);
            Bitfield all = Bitfield.full(10);
            for (int i = 0; i < 9; i++) p.addPeer(bits(10, 0, 1, 2, 3, 4, 5, 6, 7, 8)); // piece 9 is the rarest by far
            p.addPeer(all);
            firsts.add(p.pick(all, "A", 1).get(0).piece());
        }
        assertTrue(firsts.size() > 3, "random start should not always pick the same piece: " + firsts);
        // once the start is over the rarest piece wins
        PiecePicker p = picker(10, PL, 1, 7);
        Bitfield all = Bitfield.full(10);
        for (int i = 0; i < 9; i++) p.addPeer(bits(10, 0, 1, 2, 3, 4, 5, 6, 7, 8));
        p.addPeer(all);
        p.markHave(0);
        assertEquals(9, p.pick(all, "A", 1).get(0).piece());
    }

    @Test void blocksAreAssembledIntoAPieceAndFailureRestartsIt() {
        PiecePicker p = picker(1, 4096, 0, 1);
        Bitfield all = Bitfield.full(1);
        p.addPeer(all);
        List<PiecePicker.Block> blocks = p.pick(all, "A", 10);
        assertEquals(4, blocks.size());
        assertEquals(4096, blocks.get(1).begin());
        byte[] data = new byte[PL];
        new Random(3).nextBytes(data);
        for (int i = 0; i < 3; i++) {
            PiecePicker.Received r = p.received("A", 0, i * 4096, Arrays.copyOfRange(data, i * 4096, (i + 1) * 4096));
            assertEquals(PiecePicker.Result.ACCEPTED, r.result());
        }
        assertEquals(PiecePicker.Result.DUPLICATE, p.received("A", 0, 0, Arrays.copyOfRange(data, 0, 4096)).result());
        assertEquals(PiecePicker.Result.UNEXPECTED, p.received("A", 0, 100, new byte[4096]).result());
        assertEquals(PiecePicker.Result.UNEXPECTED, p.received("A", 5, 0, new byte[4096]).result());
        PiecePicker.Received done = p.received("A", 0, 3 * 4096, Arrays.copyOfRange(data, 3 * 4096, PL));
        assertEquals(PiecePicker.Result.PIECE_COMPLETE, done.result());
        assertArrayEquals(data, done.pieceData());
        assertEquals(Set.of("A"), done.contributors());
        assertTrue(p.pick(all, "B", 10).isEmpty() || p.endgame()); // nothing new while it awaits its verdict
        p.pieceFailed(0);
        assertEquals(4, p.pick(all, "B", 10).size());
        p.pieceVerified(0);
        assertTrue(p.complete());
    }

    @Test void releasedRequestsCanBeAskedAgain() {
        PiecePicker p = picker(1, PL, 0, 1);
        Bitfield all = Bitfield.full(1);
        p.addPeer(all);
        PiecePicker.Block b = p.pick(all, "A", 1).get(0);
        p.release("A", b);
        assertEquals(List.of(b), p.pick(all, "B", 1));
        p.releaseAll("B");
        assertEquals(List.of(b), p.pick(all, "C", 1));
    }

    @Test void endgameRequestsOutstandingBlocksFromOtherPeersAndCancelsTheLosers() {
        PiecePicker p = picker(3, 8192, 0, 1); // 2 blocks per piece
        Bitfield all = Bitfield.full(3);
        p.addPeer(all);
        List<PiecePicker.Block> a = p.pick(all, "A", 4);
        assertEquals(4, a.size());
        assertFalse(p.endgame(), "one piece is still unstarted");
        List<PiecePicker.Block> b = p.pick(all, "B", 2);
        assertEquals(2, b.size());
        assertTrue(b.stream().noneMatch(a::contains), "no duplicates before endgame");
        assertTrue(p.endgame());
        List<PiecePicker.Block> dup = p.pick(all, "B", 3);
        assertEquals(3, dup.size());
        assertTrue(a.containsAll(dup), "endgame duplicates blocks other peers were asked for");
        assertTrue(p.pick(all, "B", 3).stream().noneMatch(dup::contains), "never the same block twice from one peer");
        PiecePicker.Block first = dup.get(0);
        assertEquals(1, p.pick(all, "C", 20).stream().filter(first::equals).count());
        assertEquals(0, p.pick(all, "D", 20).stream().filter(first::equals).count(), "at most three peers per block");
        PiecePicker.Received r = p.received("A", first.piece(), first.begin(), new byte[first.length()]);
        assertEquals(Set.of("B", "C"), new HashSet<>(r.cancel()));
    }

    @Test void availabilityFollowsPeersComingAndGoing() {
        PiecePicker p = picker(3, PL, 0, 1);
        Bitfield a = bits(3, 0, 1);
        p.addPeer(a);
        p.peerHas(2);
        a.set(2);
        assertEquals(1, p.availability(2));
        p.removePeer(a);
        assertEquals(0, p.availability(0) + p.availability(1) + p.availability(2));
    }
}
