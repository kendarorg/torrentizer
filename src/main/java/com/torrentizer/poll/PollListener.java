package com.torrentizer.poll;

import com.torrentizer.tracker.TrackerClient;

public interface PollListener {
    /** One hash was polled on one tracker. swarm: scrape result (null if none); announce: null if not announced. */
    void onPoll(String tracker, String hash, TrackerClient.Swarm swarm, TrackerClient.Announce announce);

    /** Health of a tracker changed (success after failure, failure, disabled). */
    void onTrackerHealth(String tracker, TrackerHealth.Snapshot health);
}
