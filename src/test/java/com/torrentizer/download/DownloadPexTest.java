package com.torrentizer.download;

import com.torrentizer.probe.ConnectionBudget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class DownloadPexTest {
    @TempDir Path dir;

    @Test void peersFromPexJoinTheDownloadAndAreReported() throws Exception {
        TestTorrent t = TestTorrent.of("pex", 16384, 8 * 16384L);
        List<InetSocketAddress> reported = new CopyOnWriteArrayList<>();
        DownloadListener ev = new DownloadListener() {
            @Override public void onPeers(String hash, List<InetSocketAddress> peers) { reported.addAll(peers); }
        };
        try (FakeSeeder seeder = FakeSeeder.complete(t);
             FakeSeeder other = FakeSeeder.complete(t);
             Download d = new Download(t.hash(), t.info(), dir, DownloadSettings::defaults, ProgressStore.NONE, ev, new RateLimiter(0), new RateLimiter(0),
                     new byte[20], System::currentTimeMillis, new Random(5))) {
            seeder.pex = List.of(other.address());
            d.resume();
            d.addPeers(List.of(seeder.address()));
            ConnectionBudget budget = new ConnectionBudget();
            long end = System.currentTimeMillis() + 20_000;
            while (d.state() != Download.State.COMPLETE && System.currentTimeMillis() < end) {
                d.dispatch(budget, 100);
                d.tick();
                Thread.sleep(20);
            }
            assertEquals(Download.State.COMPLETE, d.state());
            assertEquals(List.of(other.address()), reported);
            assertTrue(t.writtenTo(dir));
        }
    }
}
