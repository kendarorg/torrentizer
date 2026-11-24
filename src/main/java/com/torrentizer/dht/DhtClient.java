package com.torrentizer.dht;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

/** Looks up the peers of a torrent in the DHT. Outbound only: nothing is announced and nothing depends on inbound traffic. */
public interface DhtClient extends AutoCloseable {
    /**
     * Runs a get_peers lookup for the hash (lowercase hex) and returns the peers found, possibly none.
     * @throws IOException if the DHT is not usable (not started, no network): counts as a failure of the "tracker"
     */
    List<InetSocketAddress> lookup(String hexHash, Duration timeout) throws IOException, InterruptedException;

    @Override
    default void close() {}
}
