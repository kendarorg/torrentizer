package com.torrentizer.probe;

import com.torrentizer.peer.FakePeer;
import com.torrentizer.peer.TorrentInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class PexEngineTest {
    final byte[] meta = FakePeer.info("movie", List.of(new TorrentInfo.FileEntry("movie/movie.mkv", 20L << 20)));
    final String hash = TorrentInfo.sha1Hex(meta);
    final List<FakePeer> fakes = new ArrayList<>();
    final List<List<InetSocketAddress>> pexEvents = new CopyOnWriteArrayList<>();
    ProbeEngine engine;

    @AfterEach void tearDown() {
        if (engine != null) engine.close();
        fakes.forEach(FakePeer::close);
    }

    @Test void peersLearnedThroughPexJoinThePeerSetAndAreReported() throws Exception {
        engine = new ProbeEngine(ProbeSettings::defaults, new ProbeListener() {
            public void onMetadata(String h, TorrentInfo info, long ms) {}
            public void onProbe(String h) {}
            @Override public void onPeers(String h, List<InetSocketAddress> peers) { pexEvents.add(peers); }
        }, System::currentTimeMillis, false);
        FakePeer p = new FakePeer(HexFormat.of().parseHex(hash), meta, 1280);
        fakes.add(p);
        InetSocketAddress a = new InetSocketAddress("127.0.0.1", 40001), b = new InetSocketAddress("127.0.0.1", 40002);
        p.pexPeers = List.of(a, b);
        engine.register(hash, 0);
        engine.addPeers(hash, List.of(p.address()));
        engine.dispatch();
        for (int i = 0; i < 100 && pexEvents.isEmpty(); i++) Thread.sleep(50);
        assertEquals(1, pexEvents.size());
        assertEquals(List.of(a, b), pexEvents.get(0));
        assertEquals(3, engine.snapshot(hash).known());             // the probed peer plus the two it told us about
        assertEquals(0, engine.addPeers(hash, List.of(a, b)));       // and they are known now
    }
}
