package com.torrentizer.dht;

import lbms.plugins.mldht.DHTConfiguration;
import lbms.plugins.mldht.kad.DHT;
import lbms.plugins.mldht.kad.DHTLogger;
import lbms.plugins.mldht.kad.DHTStatus;
import lbms.plugins.mldht.kad.tasks.PeerLookupTask;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * {@link DhtClient} on the mldht library (the8472/mldht). The DHT node starts on the first lookup, as a plain IPv4 node on an
 * ephemeral UDP port: it needs a socket to receive the replies to its own queries, but nothing relies on being reachable.
 * Lookups never announce.
 */
public final class MlDhtClient implements DhtClient {
    private static final List<String> BOOTSTRAP = List.of("router.bittorrent.com:6881", "dht.transmissionbt.com:6881", "dht.libtorrent.org:25401", "router.utorrent.com:6881");

    private final Path storage;
    private DHT dht;

    public MlDhtClient(Path storage) { this.storage = storage; }

    private synchronized DHT node() throws IOException {
        if (dht != null) return dht;
        DHT.setLogger(new DHTLogger() {
            @Override public void log(String message, DHT.LogLevel level) {}
            @Override public void log(Throwable error, DHT.LogLevel level) {}
        });
        try { java.nio.file.Files.createDirectories(storage); } catch (IOException ignored) { /* the DHT then just cannot persist anything */ }
        DHT d = new DHT(DHT.DHTtype.IPV4_DHT);
        d.start(new DHTConfiguration() {
            @Override public boolean isPersistingID() { return false; }
            @Override public Path getStoragePath() { return storage; }
            @Override public int getListeningPort() { return 0; }
            @Override public boolean noRouterBootstrap() { return false; }
            @Override public boolean allowMultiHoming() { return false; }
        });
        for (String router : BOOTSTRAP) { // in addition to the library's own router list, some of which are gone
            int i = router.lastIndexOf(':');
            d.addDHTNode(router.substring(0, i), Integer.parseInt(router.substring(i + 1)));
        }
        d.bootstrap();
        dht = d;
        return d;
    }

    @Override
    public List<InetSocketAddress> lookup(String hexHash, Duration timeout) throws IOException, InterruptedException {
        DHT d = node();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (d.getStatus() != DHTStatus.Running && d.getNode().getNumEntriesInRoutingTable() < 8) { // still bootstrapping
            if (System.nanoTime() > deadline) throw new IOException("DHT not ready (" + d.getNode().getNumEntriesInRoutingTable() + " nodes known)");
            Thread.sleep(250);
        }
        Set<InetSocketAddress> found = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(1);
        PeerLookupTask task = d.createPeerLookup(HexFormat.of().parseHex(hexHash));
        if (task == null) throw new IOException("DHT cannot start a lookup (no usable socket)");
        task.setNoAnnounce(true);
        task.setResultHandler((node, item) -> {
            InetSocketAddress a = item.toSocketAddress();
            if (a != null && a.getPort() > 0) found.add(a);
        });
        task.addListener(t -> done.countDown());
        d.getTaskManager().addTask(task);
        try {
            done.await(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } finally {
            if (!task.isFinished()) task.kill();
        }
        task.getReturnedItems().forEach(item -> {
            InetSocketAddress a = item.toSocketAddress();
            if (a != null && a.getPort() > 0) found.add(a);
        });
        return List.copyOf(found);
    }

    @Override
    public synchronized void close() {
        if (dht != null) dht.stop();
        dht = null;
    }
}
