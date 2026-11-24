package com.torrentizer.peer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PeerProbeTest {
    static final List<TorrentInfo.FileEntry> FILES = List.of(new TorrentInfo.FileEntry("movie/movie.mkv", 20L << 20));
    final List<FakePeer> peers = new ArrayList<>();
    final byte[] meta = FakePeer.info("movie", FILES);
    final String hash = TorrentInfo.sha1Hex(meta);

    @AfterEach void tearDown() { peers.forEach(FakePeer::close); }

    FakePeer peer(FakePeer.Mode mode) throws IOException {
        FakePeer p = new FakePeer(HexFormat.of().parseHex(hash), meta, 1280);
        p.mode = mode;
        peers.add(p);
        return p;
    }

    PeerProbe.Outcome probe(FakePeer p, String h, int knownPieces, boolean wantMeta) {
        return PeerProbe.run(new PeerProbe.Params(p.address(), h, PeerConnection.newPeerId(), knownPieces, wantMeta, 2000, 3000, 8000));
    }

    @Test void metadataIsMultiPiece() {
        assertTrue(meta.length > MetadataTransfer.PIECE);
    }

    @Test void haveAllFetchesAndVerifiesMetadata() throws Exception {
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        var out = probe(p, hash, -1, true);
        assertEquals(PeerProbe.Status.REACHABLE, out.status());
        assertTrue(out.seed());
        assertNotNull(out.info());
        assertEquals("movie", out.info().name());
        assertEquals(20L << 20, out.info().totalSize());
        assertEquals(1280, out.info().pieces());
        assertEquals(2, p.metadataRequests.get());
    }

    @Test void fullBitfieldIsSeedOnceMetadataGivesPieceCount() throws Exception {
        FakePeer p = peer(FakePeer.Mode.BITFIELD);
        p.bits = Bitfield.full(1280);
        var out = probe(p, hash, -1, true);
        assertTrue(out.seed());
        assertNotNull(out.info());
    }

    @Test void partialBitfieldIsReachableNotSeed() throws Exception {
        FakePeer p = peer(FakePeer.Mode.BITFIELD);
        Bitfield b = Bitfield.full(1280);
        p.bits = Bitfield.empty(1280);
        for (int i = 0; i < 1279; i++) p.bits.set(i); // one piece missing
        var out = probe(p, hash, 1280, false);
        assertEquals(PeerProbe.Status.REACHABLE, out.status());
        assertFalse(out.seed());
        assertNull(out.info());
        assertEquals(0, p.metadataRequests.get());
        assertTrue(b.complete(1280));
    }

    @Test void bitfieldIsKeptWhenPieceCountUnknown() throws Exception {
        FakePeer p = peer(FakePeer.Mode.BITFIELD);
        p.bits = Bitfield.full(1280);
        var out = probe(p, hash, -1, false);
        assertFalse(out.seed());
        assertNotNull(out.bits());
        assertTrue(out.bits().complete(1280));
    }

    @Test void haveNoneIsReachable() throws Exception {
        var out = probe(peer(FakePeer.Mode.HAVE_NONE), hash, 1280, false);
        assertEquals(PeerProbe.Status.REACHABLE, out.status());
        assertFalse(out.seed());
    }

    @Test void metadataThatDoesNotMatchTheHashIsRejected() throws Exception {
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        p.corruptMetadata = true;
        var out = probe(p, hash, -1, true);
        assertEquals(PeerProbe.Status.BAD_DATA, out.status());
        assertNull(out.info());
    }

    @Test void peerForAnotherHashFailsTheHandshake() throws Exception {
        FakePeer p = peer(FakePeer.Mode.HAVE_ALL);
        var out = probe(p, "11".repeat(20), -1, true);
        assertEquals(PeerProbe.Status.BAD_HANDSHAKE, out.status());
    }

    @Test void closedPortIsUnreachable() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }
        var out = PeerProbe.run(new PeerProbe.Params(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), hash,
                PeerConnection.newPeerId(), -1, true, 1000, 1000, 3000));
        assertEquals(PeerProbe.Status.UNREACHABLE, out.status());
    }

    @Test void silentPeerIsReachableAfterTheReadTimeout() throws Exception {
        FakePeer p = peer(FakePeer.Mode.SILENT);
        var out = PeerProbe.run(new PeerProbe.Params(p.address(), hash, PeerConnection.newPeerId(), 1280, false, 1000, 500, 3000));
        assertEquals(PeerProbe.Status.REACHABLE, out.status());
        assertFalse(out.seed());
    }

    @Test void bitfieldCompleteness() {
        Bitfield b = Bitfield.empty(10);
        for (int i = 0; i < 9; i++) b.set(i);
        assertFalse(b.complete(10));
        b.set(9);
        assertTrue(b.complete(10));
        assertEquals(10, b.count(10));
        assertFalse(Bitfield.ofPayload(new byte[]{(byte) 0xff}).complete(10)); // too short for 10 pieces
        assertTrue(Bitfield.ofPayload(new byte[]{(byte) 0xff, (byte) 0xff}).complete(10));
    }
}
