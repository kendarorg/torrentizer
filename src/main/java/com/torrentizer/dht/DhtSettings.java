package com.torrentizer.dht;

import com.torrentizer.probe.AdaptiveSettings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DHT tunables. ratePerMin caps the lookups started per minute (its own rate limit, separate from the trackers);
 * a hash is looked up only when its trackers are all dead or it has fewer than minPeers known peers.
 */
public record DhtSettings(boolean enabled, int ratePerMin, int minPeers, int lookupTimeoutSec) {
    public static DhtSettings defaults() { return new DhtSettings(true, 6, 10, 30); }

    public static DhtSettings fromMap(Map<String, String> m) {
        DhtSettings d = defaults();
        DhtSettings s = new DhtSettings(AdaptiveSettings.bool(m, "dhtEnabled", d.enabled), AdaptiveSettings.num(m, "dhtRatePerMin", d.ratePerMin),
                AdaptiveSettings.num(m, "dhtMinPeers", d.minPeers), AdaptiveSettings.num(m, "dhtLookupTimeoutSec", d.lookupTimeoutSec));
        if (s.ratePerMin < 1 || s.ratePerMin > 600) throw new IllegalArgumentException("dhtRatePerMin must be between 1 and 600");
        if (s.minPeers < 0) throw new IllegalArgumentException("dhtMinPeers cannot be negative");
        if (s.lookupTimeoutSec < 1) throw new IllegalArgumentException("dhtLookupTimeoutSec must be at least 1");
        return s;
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("dhtEnabled", String.valueOf(enabled));
        m.put("dhtRatePerMin", String.valueOf(ratePerMin));
        m.put("dhtMinPeers", String.valueOf(minPeers));
        m.put("dhtLookupTimeoutSec", String.valueOf(lookupTimeoutSec));
        return m;
    }
}
