package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PexTest {
    final List<FakePeer> fakes = new ArrayList<>();

    @AfterEach void tearDown() { fakes.forEach(FakePeer::close); }

    static InetSocketAddress addr(String ip, int port) throws Exception {
        return new InetSocketAddress(InetAddress.getByName(ip), port);
    }

    @Test void parsesCompactIpv4AndIpv6Peers() throws Exception {
        List<InetSocketAddress> in = List.of(addr("10.1.2.3", 6881), addr("192.168.0.9", 51413), addr("2001:db8::1", 4000));
        assertEquals(in, Pex.parse(Pex.encode(in)));
    }

    @Test void ignoresFlagsPortZeroAndTruncatedEntries() throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        // 1 good peer, 1 with port 0, then 3 stray bytes
        m.put("added", new byte[]{1, 2, 3, 4, 0x1a, (byte) 0xe1, 5, 6, 7, 8, 0, 0, 9, 9, 9});
        m.put("added.f", new byte[]{0x10, 0x00});
        m.put("dropped", new byte[]{9, 9, 9, 9, 0, 80});
        assertEquals(List.of(addr("1.2.3.4", 6881)), Pex.parse(Bencode.encode(m)));
        assertEquals(List.of(), Pex.parse(Bencode.encode(Map.of())));
    }

    @Test void rejectsGarbage() {
        assertThrows(IOException.class, () -> Pex.parse(new byte[]{'x', 'y'}));
        assertThrows(IOException.class, () -> Pex.parse(Bencode.encode(List.of(1, 2))));
    }

    @Test void capsThePeersOfOneMessage() throws Exception {
        List<InetSocketAddress> many = new ArrayList<>();
        for (int i = 0; i < 500; i++) many.add(addr("10.0." + (i / 200) + "." + (i % 200 + 1), 1000 + i));
        assertEquals(Pex.MAX_PER_MESSAGE, Pex.parse(Pex.encode(many)).size());
    }

    @Test void probeCollectsThePeersAPeerExchanges() throws Exception {
        byte[] meta = FakePeer.info("movie", List.of(new TorrentInfo.FileEntry("movie/movie.mkv", 20L << 20)));
        String hash = TorrentInfo.sha1Hex(meta);
        FakePeer p = new FakePeer(HexFormat.of().parseHex(hash), meta, 1280);
        fakes.add(p);
        p.pexPeers = List.of(addr("10.9.8.7", 6881), addr("10.9.8.8", 6882));
        var out = PeerProbe.run(new PeerProbe.Params(p.address(), hash, PeerConnection.newPeerId(), -1, true, 2000, 3000, 8000));
        assertEquals(PeerProbe.Status.REACHABLE, out.status());
        assertTrue(out.seed());
        assertEquals(p.pexPeers, out.pex());
    }

    @Test void probeOfAPeerWithoutPexReturnsNoPeersAndDoesNotWait() throws Exception {
        byte[] meta = FakePeer.info("movie", List.of(new TorrentInfo.FileEntry("movie/movie.mkv", 20L << 20)));
        String hash = TorrentInfo.sha1Hex(meta);
        FakePeer p = new FakePeer(HexFormat.of().parseHex(hash), meta, 1280);
        fakes.add(p);
        long t = System.currentTimeMillis();
        var out = PeerProbe.run(new PeerProbe.Params(p.address(), hash, PeerConnection.newPeerId(), -1, true, 2000, 3000, 8000));
        assertEquals(List.of(), out.pex());
        assertTrue(System.currentTimeMillis() - t < 1200, "no lingering for PEX when the peer does not offer it");
    }

    @Test void flagsAreKeptPerPeerAndMissingMeansUnknown() throws Exception {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("added", new byte[]{1, 2, 3, 4, 0x1a, (byte) 0xe1, 5, 6, 7, 8, 0, 0, 9, 9, 9, 9, 0x1a, (byte) 0xe2});
        m.put("added.f", new byte[]{0x02, 0x10, 0x00});   // the middle entry (port 0) is skipped but still consumes a flag byte
        List<Pex.Entry> e = Pex.parseEntries(Bencode.encode(m));
        assertEquals(2, e.size());
        assertTrue(e.get(0).mayHaveUtp());
        assertFalse(e.get(1).mayHaveUtp());
        m.remove("added.f");
        assertTrue(Pex.parseEntries(Bencode.encode(m)).get(0).mayHaveUtp());
    }
}
