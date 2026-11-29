package com.torrentizer.group;

import java.util.Comparator;

/**
 * Candidate order inside a group: live first, the user's pick, then ready ones, then by confirmed seeds, reachable peers and
 * how quickly the metadata arrived. Scrape counts only break ties: they include peers an outbound-only client can never reach.
 */
public final class Ranking {
    private Ranking() {}

    public static final Comparator<Candidate> ORDER = Comparator.<Candidate>comparingInt(c -> c.state == CandidateState.DOWNLOADED ? 0 : c.state.live() ? 1 : 2)
            .thenComparing(c -> c.promoted ? 0 : 1)
            .thenComparing(c -> c.state == CandidateState.READY ? 0 : 1)
            .thenComparing(Comparator.<Candidate>comparingInt(c -> c.confirmedSeeds).reversed())
            .thenComparing(Comparator.<Candidate>comparingInt(c -> c.reachablePeers).reversed())
            .thenComparingLong(c -> c.metadataMs > 0 ? c.metadataMs : Long.MAX_VALUE)
            .thenComparing(Comparator.<Candidate>comparingInt(c -> c.seeders + c.leechers + c.peers.size()).reversed())
            .thenComparing(c -> c.hash);
}
