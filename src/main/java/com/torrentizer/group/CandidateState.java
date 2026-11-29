package com.torrentizer.group;

public enum CandidateState {
    /** Polled, no peer seen yet. */
    WATCHING,
    /** A tracker reported seeders or leechers, returned peers, or a peer was reached. */
    ALIVE,
    /** Metadata received, content check passed and at least one confirmed seed: can be downloaded. Not persisted (re-proven after a restart). */
    READY,
    /** The metadata failed the content check; see Candidate.rejectReason. */
    REJECTED,
    /** The watch window ran out. */
    EXPIRED,
    /** Removed by the user, or no longer needed. */
    DROPPED,
    /** Its download stalled or failed and was replaced. */
    FAILED,
    /** Its download completed and verified: this candidate won the group. */
    DOWNLOADED;

    public boolean live() { return this == WATCHING || this == ALIVE || this == READY; }
}
