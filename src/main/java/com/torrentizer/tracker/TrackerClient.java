package com.torrentizer.tracker;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Talks to one tracker (UDP BEP 15 or HTTP). Instances are used by a single poller thread. */
public interface TrackerClient extends AutoCloseable {
    record Swarm(int seeders, int leechers) {
        public boolean alive() { return seeders + leechers > 0; }
    }

    /** minIntervalSec: the tracker's hard minimum between announces, 0 if it does not say. */
    record Announce(int intervalSec, int minIntervalSec, int seeders, int leechers, List<InetSocketAddress> peers) {}

    byte[] PEER_ID = peerId();

    /** Most hashes one scrape request may carry. */
    int maxScrapeBatch();

    /** Scrapes the hashes (lowercase hex) in as few requests as possible. Null if this tracker does not support scrape. */
    Map<String, Swarm> scrape(List<String> hexHashes) throws IOException, InterruptedException;

    Announce announce(String hexHash) throws IOException, InterruptedException;

    @Override
    default void close() {}

    /** Client for the tracker URL, or null for an unsupported scheme. */
    static TrackerClient of(String url, Duration timeout) {
        try {
            URI u = URI.create(url);
            String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            if (s.equals("udp") && u.getHost() != null && u.getPort() > 0) return new UdpTrackerClient(u.getHost(), u.getPort(), timeout);
            if ((s.equals("http") || s.equals("https")) && u.getHost() != null) return new HttpTrackerClient(url, timeout);
        } catch (IllegalArgumentException ignored) {}
        return null;
    }

    private static byte[] peerId() {
        byte[] id = new byte[20];
        new SecureRandom().nextBytes(id);
        byte[] prefix = "-TH0100-".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, id, 0, prefix.length);
        return id;
    }
}
