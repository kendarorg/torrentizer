package com.torrentizer.download;

import java.net.InetSocketAddress;
import java.util.List;

/** Called from download threads, never while the download holds a lock. */
public interface DownloadListener {
    /** A piece was verified and written. */
    default void onPiece(String hash, int verified, int total) {}

    /** Every piece is verified and written. */
    default void onComplete(String hash) {}

    /** The download cannot continue (for example the disk is full). */
    default void onFailed(String hash, String reason) {}

    /** A peer sent bad data too often and will not be dialed again. */
    default void onBan(String hash, String peer) {}

    /** A connected peer told us about other peers of this torrent (ut_pex); they were added to the download's own peer list. */
    default void onPeers(String hash, List<InetSocketAddress> peers) {}
}
