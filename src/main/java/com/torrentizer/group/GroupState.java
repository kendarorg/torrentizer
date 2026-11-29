package com.torrentizer.group;

public enum GroupState {
    /** Candidates are being watched. */
    ACTIVE,
    /** Every candidate expired or was dropped without a working source; the user can repeat the search. */
    NO_WORKING_SOURCE,
    /** One download completed and verified; polling stopped. */
    COMPLETE,
    CANCELLED
}
