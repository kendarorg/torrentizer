package com.torrentizer.probe;

import com.torrentizer.peer.TorrentInfo;

import java.net.InetSocketAddress;
import java.util.List;

/** Called from probe threads, never while the engine holds a lock. */
public interface ProbeListener {
    /** Verified metadata arrived for the hash, {@code elapsedMs} after it was registered. Called once per hash. */
    void onMetadata(String hash, TorrentInfo info, long elapsedMs);

    /** A probe finished: peer counts or the seed count of the hash may have changed. */
    void onProbe(String hash);

    /** A connected peer told us about peers of the hash (ut_pex); the new ones are already in the engine's peer set. */
    default void onPeers(String hash, List<InetSocketAddress> peers) {}
}
