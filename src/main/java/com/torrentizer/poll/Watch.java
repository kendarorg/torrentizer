package com.torrentizer.poll;

/** What the scheduler needs to know about a watched hash: when it was added and when a peer was last seen. */
public final class Watch {
    public final long addedAt;
    private volatile long lastPeerAt;

    public Watch(long addedAt, long lastPeerAt) {
        this.addedAt = addedAt;
        this.lastPeerAt = lastPeerAt;
    }

    public long lastPeerAt() { return lastPeerAt; }

    public void peerSeen(long now) { lastPeerAt = now; }
}
