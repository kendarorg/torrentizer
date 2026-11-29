package com.torrentizer.download;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Download tunables. Rates are in KiB/s (0 = unlimited). Stored as strings in the settings table; the environment
 * variables DOWNLOAD_DIR, DOWNLOAD_BLOCK_SIZE, DOWNLOAD_PEER_REQUESTS, DOWNLOAD_MAX_PEERS, DOWNLOAD_MAX_RATE_KB and
 * UPLOAD_MAX_RATE_KB provide the defaults (see ServerConfig).
 * Race: perDownloadMaxRateKb caps the priority download; the throttled one gets raceThrottleSharePct percent of the faster
 * of the global rate and the winner's measured speed (at least 16 KiB/s); priority is re-ranked every raceReRankSec seconds;
 * a download with no data for stallTimeoutSec seconds is stalled and replaced.
 */
public record DownloadSettings(String downloadDir, int blockSize, int peerRequests, int maxPeers, int uploadSlots, long maxDownloadBps,
                               long maxUploadBps, int banThreshold, int randomStartPieces, int connectTimeoutMs, int idleTimeoutMs,
                               int requestTimeoutMs, int persistIntervalSec, boolean verifyOnResume,
                               long perDownloadBps, int raceSharePct, int reRankSec, int stallTimeoutSec, String completedDir) {
    public static DownloadSettings defaults() {
        return new DownloadSettings("downloads", 16384, 8, 30, 4, 0, 0, 3, 4, 4000, 120_000, 30_000, 10, true, 0, 10, 180, 120, "completed");
    }

    /** Defaults overridden by the given values (unknown keys ignored); throws IllegalArgumentException if inconsistent. */
    public static DownloadSettings fromMap(Map<String, String> m) {
        DownloadSettings d = defaults();
        String dir = m.get("downloadDir");
        String done = m.get("completedDir");
        DownloadSettings s = new DownloadSettings(dir == null || dir.isBlank() ? d.downloadDir : dir.trim(),
                (int) num(m, "downloadBlockSize", d.blockSize, 1), (int) num(m, "downloadPeerRequests", d.peerRequests, 1),
                (int) num(m, "downloadMaxPeers", d.maxPeers, 1), (int) num(m, "uploadSlots", d.uploadSlots, 1),
                num(m, "downloadMaxRateKb", d.maxDownloadBps / 1024, 1) * 1024, num(m, "uploadMaxRateKb", d.maxUploadBps / 1024, 1) * 1024,
                (int) num(m, "downloadBanThreshold", d.banThreshold, 1), d.randomStartPieces, d.connectTimeoutMs, d.idleTimeoutMs,
                d.requestTimeoutMs, (int) num(m, "downloadPersistSec", d.persistIntervalSec, 1), d.verifyOnResume,
                num(m, "perDownloadMaxRateKb", d.perDownloadBps / 1024, 1) * 1024, (int) num(m, "raceThrottleSharePct", d.raceSharePct, 1),
                (int) num(m, "raceReRankSec", d.reRankSec, 1), (int) num(m, "stallTimeoutSec", d.stallTimeoutSec, 1),
                done == null || done.isBlank() ? d.completedDir : done.trim());
        if (s.completedDir.isEmpty()) throw new IllegalArgumentException("completedDir cannot be empty");
        if (s.blockSize < 1024 || s.blockSize > 32768) throw new IllegalArgumentException("downloadBlockSize must be between 1024 and 32768");
        if (s.peerRequests < 1 || s.maxPeers < 1) throw new IllegalArgumentException("downloadPeerRequests and downloadMaxPeers must be at least 1");
        if (s.uploadSlots < 0 || s.maxDownloadBps < 0 || s.maxUploadBps < 0) throw new IllegalArgumentException("download rates and slots cannot be negative");
        if (s.banThreshold < 1 || s.persistIntervalSec < 1) throw new IllegalArgumentException("downloadBanThreshold and downloadPersistSec must be at least 1");
        if (s.perDownloadBps < 0) throw new IllegalArgumentException("perDownloadMaxRateKb cannot be negative");
        if (s.raceSharePct < 1 || s.raceSharePct > 100) throw new IllegalArgumentException("raceThrottleSharePct must be between 1 and 100");
        if (s.reRankSec < 1 || s.stallTimeoutSec < 1) throw new IllegalArgumentException("raceReRankSec and stallTimeoutSec must be at least 1");
        return s;
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("downloadDir", downloadDir);
        m.put("downloadBlockSize", String.valueOf(blockSize));
        m.put("downloadPeerRequests", String.valueOf(peerRequests));
        m.put("downloadMaxPeers", String.valueOf(maxPeers));
        m.put("uploadSlots", String.valueOf(uploadSlots));
        m.put("downloadMaxRateKb", String.valueOf(maxDownloadBps / 1024));
        m.put("uploadMaxRateKb", String.valueOf(maxUploadBps / 1024));
        m.put("downloadBanThreshold", String.valueOf(banThreshold));
        m.put("downloadPersistSec", String.valueOf(persistIntervalSec));
        m.put("perDownloadMaxRateKb", String.valueOf(perDownloadBps / 1024));
        m.put("raceThrottleSharePct", String.valueOf(raceSharePct));
        m.put("raceReRankSec", String.valueOf(reRankSec));
        m.put("stallTimeoutSec", String.valueOf(stallTimeoutSec));
        m.put("completedDir", completedDir);
        return m;
    }

    public DownloadSettings withDir(String dir) {
        return new DownloadSettings(dir, blockSize, peerRequests, maxPeers, uploadSlots, maxDownloadBps, maxUploadBps, banThreshold,
                randomStartPieces, connectTimeoutMs, idleTimeoutMs, requestTimeoutMs, persistIntervalSec, verifyOnResume,
                perDownloadBps, raceSharePct, reRankSec, stallTimeoutSec, completedDir);
    }

    private static long num(Map<String, String> m, String key, long def, long unit) {
        String v = m.get(key);
        if (v == null || v.isBlank()) return def;
        try {
            return (long) (Double.parseDouble(v.trim()) * unit);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid number for " + key);
        }
    }
}
