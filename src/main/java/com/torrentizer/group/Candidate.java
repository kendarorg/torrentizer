package com.torrentizer.group;

import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.poll.Watch;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** One hash of a group. Peers and per-tracker swarm counts live in memory only. */
public final class Candidate {
    public final String hash, name, magnet, source;
    public final long sizeBytes, addedAt, expiresAt;
    public final List<String> trackers;
    public final Watch watch;
    public volatile CandidateState state;
    public volatile boolean promoted;
    public volatile int seeders, leechers;
    /** Latest scrape or announce counts per tracker URL: {seeders, leechers}. */
    public final Map<String, int[]> trackerSwarm = new ConcurrentHashMap<>();
    public final Set<String> peers = ConcurrentHashMap.newKeySet();
    /** Probe results (memory only, except the rejection reason): peers confirmed complete, peers that completed a handshake. */
    public volatile int confirmedSeeds, reachablePeers;
    /** Verified metadata and how long it took after the hash was registered (0 = not yet); checkPassed once the content check passed. */
    public volatile TorrentInfo info;
    public volatile long metadataMs;
    public volatile boolean checkPassed;
    /** Why the content check rejected this candidate; null otherwise. */
    public volatile String rejectReason;

    public Candidate(String hash, String name, String magnet, String source, long sizeBytes, List<String> trackers,
                     CandidateState state, boolean promoted, long addedAt, long expiresAt, long lastPeerAt, int seeders, int leechers, String rejectReason) {
        this.hash = hash;
        this.name = name;
        this.magnet = magnet;
        this.source = source;
        this.sizeBytes = sizeBytes;
        this.trackers = List.copyOf(trackers);
        this.state = state;
        this.promoted = promoted;
        this.addedAt = addedAt;
        this.expiresAt = expiresAt;
        this.watch = new Watch(addedAt, lastPeerAt);
        this.seeders = seeders;
        this.leechers = leechers;
        this.rejectReason = rejectReason;
    }
}
