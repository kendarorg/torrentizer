package com.torrentizer.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Settings of the server mode. Read from an optional JSON file (CONFIG_FILE, default {DATA_DIR}/config.json) and
 * overridden by environment variables: JACKETT_URL, JACKETT_API_KEY (external Jackett; with neither, a portable Jackett is
 * downloaded into ./.localJackett (working directory) and run on localhost:JACKETT_PORT, default 9117; JACKETT_EMBEDDED=false disables that),
 * JACKETT_CONFIG_DIR (mounted config folder of a Jackett container: the API key is read from its ServerConfig.json), PORT, DATA_DIR, DOWNLOAD_DIR, CONFIG_FILE,
 * DISABLED_ENGINES (comma separated),
 * POLL_INTERVAL_SEC (active poll interval), WATCH_MIN_HOURS, WATCH_MAX_HOURS, PROBE_GLOBAL_CONNECTIONS, PROBE_HASH_CONNECTIONS,
 * PROBE_CONNECT_TIMEOUT_MS (defaults of the polling and probe settings),
 * DOWNLOAD_BLOCK_SIZE (bytes), DOWNLOAD_PEER_REQUESTS (outstanding requests per peer), DOWNLOAD_MAX_PEERS (per download),
 * DOWNLOAD_MAX_RATE_KB and UPLOAD_MAX_RATE_KB (global KiB/s, 0 = unlimited; defaults of the download settings),
 * POLL_IDLE_SEC and POLL_SILENT_SEC (slower poll intervals), CONNECTIONS_ADAPTIVE (true/false), CONNECTIONS_MIN and CONNECTIONS_MAX (bounds of the adaptive
 * connection limit), DHT_ENABLED, DHT_RATE_PER_MIN (DHT lookups per minute), DHT_MIN_PEERS (look up hashes with fewer known peers),
 * DOWNLOAD_PER_RATE_KB (cap of one download), RACE_THROTTLE_SHARE_PCT, RACE_RERANK_SEC, STALL_TIMEOUT_SEC (race tunables). The file may also hold "urls" (engine name to base URL) and "disabled" (list).
 */
public record ServerConfig(String jackettUrl, String jackettApiKey, boolean jackettEmbedded, int jackettPort, Path jackettConfigDir, int port, Path dataDir, Path downloadDir,
                           Map<String, String> engineUrls, Set<String> disabledEngines, Map<String, String> settingDefaults) {
    public static ServerConfig load() {
        return load(System::getenv);
    }

    public static ServerConfig load(Function<String, String> env) {
        Path data = Path.of(or(env.apply("DATA_DIR"), "data"));
        String cf = env.apply("CONFIG_FILE");
        Path file = cf != null && !cf.isBlank() ? Path.of(cf) : data.resolve("config.json");
        ObjectMapper om = new ObjectMapper();
        JsonNode j = om.createObjectNode();
        if (Files.isRegularFile(file)) {
            try { j = om.readTree(Files.readString(file)); }
            catch (Exception e) { System.err.println("Ignoring bad config " + file + ": " + e.getMessage()); }
        }
        String url = or(env.apply("JACKETT_URL"), j.path("jackettUrl").asText(null), "http://localhost:9117");
        String key = or(env.apply("JACKETT_API_KEY"), j.path("jackettApiKey").asText(null), "");
        String cfgDir = or(env.apply("JACKETT_CONFIG_DIR"), j.path("jackettConfigDir").asText(null));
        boolean external = !key.isEmpty() || !cfgDir.isEmpty() || !or(env.apply("JACKETT_URL"), j.path("jackettUrl").asText(null)).isEmpty() && false;
        boolean embedded = !external && !"false".equalsIgnoreCase(or(env.apply("JACKETT_EMBEDDED"), j.path("jackettEmbedded").asText(null)));
        int jport = Integer.parseInt(or(env.apply("JACKETT_PORT"), j.path("jackettPort").asText(null), "9117"));
        if (embedded) url = "http://127.0.0.1:" + jport;
        int port = Integer.parseInt(or(env.apply("PORT"), j.path("port").asText(null), "8080"));
        Path dl = Path.of(or(env.apply("DOWNLOAD_DIR"), j.path("downloadDir").asText(null), "downloads"));
        Path done = Path.of(or(env.apply("COMPLETED_DIR"), j.path("completedDir").asText(null), "completed"));
        Map<String, String> urls = new HashMap<>();
        j.path("urls").fields().forEachRemaining(e -> urls.put(e.getKey(), e.getValue().asText()));
        Set<String> off = new HashSet<>();
        j.path("disabled").forEach(n -> off.add(n.asText()));
        for (String n : or(env.apply("DISABLED_ENGINES")).split(",")) if (!n.isBlank()) off.add(n.trim());
        Map<String, String> poll = new HashMap<>();
        if (!or(env.apply("POLL_INTERVAL_SEC")).isEmpty()) poll.put("pollActiveSec", env.apply("POLL_INTERVAL_SEC"));
        if (!or(env.apply("WATCH_MIN_HOURS")).isEmpty()) poll.put("watchMinHours", env.apply("WATCH_MIN_HOURS"));
        if (!or(env.apply("WATCH_MAX_HOURS")).isEmpty()) poll.put("watchMaxHours", env.apply("WATCH_MAX_HOURS"));
        if (!or(env.apply("PROBE_GLOBAL_CONNECTIONS")).isEmpty()) poll.put("probeGlobalConnections", env.apply("PROBE_GLOBAL_CONNECTIONS"));
        if (!or(env.apply("PROBE_HASH_CONNECTIONS")).isEmpty()) poll.put("probeHashConnections", env.apply("PROBE_HASH_CONNECTIONS"));
        if (!or(env.apply("PROBE_CONNECT_TIMEOUT_MS")).isEmpty()) poll.put("probeConnectTimeoutMs", env.apply("PROBE_CONNECT_TIMEOUT_MS"));
        poll.put("downloadDir", dl.toString());
        poll.put("completedDir", done.toString());
        if (!or(env.apply("DOWNLOAD_BLOCK_SIZE")).isEmpty()) poll.put("downloadBlockSize", env.apply("DOWNLOAD_BLOCK_SIZE"));
        if (!or(env.apply("DOWNLOAD_PEER_REQUESTS")).isEmpty()) poll.put("downloadPeerRequests", env.apply("DOWNLOAD_PEER_REQUESTS"));
        if (!or(env.apply("DOWNLOAD_MAX_PEERS")).isEmpty()) poll.put("downloadMaxPeers", env.apply("DOWNLOAD_MAX_PEERS"));
        if (!or(env.apply("DOWNLOAD_MAX_RATE_KB")).isEmpty()) poll.put("downloadMaxRateKb", env.apply("DOWNLOAD_MAX_RATE_KB"));
        if (!or(env.apply("UPLOAD_MAX_RATE_KB")).isEmpty()) poll.put("uploadMaxRateKb", env.apply("UPLOAD_MAX_RATE_KB"));
        if (!or(env.apply("DOWNLOAD_PER_RATE_KB")).isEmpty()) poll.put("perDownloadMaxRateKb", env.apply("DOWNLOAD_PER_RATE_KB"));
        if (!or(env.apply("RACE_THROTTLE_SHARE_PCT")).isEmpty()) poll.put("raceThrottleSharePct", env.apply("RACE_THROTTLE_SHARE_PCT"));
        if (!or(env.apply("RACE_RERANK_SEC")).isEmpty()) poll.put("raceReRankSec", env.apply("RACE_RERANK_SEC"));
        if (!or(env.apply("STALL_TIMEOUT_SEC")).isEmpty()) poll.put("stallTimeoutSec", env.apply("STALL_TIMEOUT_SEC"));
        String[][] extra = {{"POLL_IDLE_SEC", "pollIdleSec"}, {"POLL_SILENT_SEC", "pollSilentSec"}, {"CONNECTIONS_ADAPTIVE", "connectionsAdaptive"},
                {"CONNECTIONS_MIN", "connectionsMin"}, {"CONNECTIONS_MAX", "connectionsMax"}, {"DHT_ENABLED", "dhtEnabled"},
                {"DHT_RATE_PER_MIN", "dhtRatePerMin"}, {"DHT_MIN_PEERS", "dhtMinPeers"}};
        for (String[] e : extra) {
            if (!or(env.apply(e[0])).isEmpty()) poll.put(e[1], env.apply(e[0]));
            else if (j.has(e[1])) poll.put(e[1], j.path(e[1]).asText());
        }
        for (String k : List.of("downloadBlockSize", "downloadPeerRequests", "downloadMaxPeers", "downloadMaxRateKb", "uploadMaxRateKb",
                "perDownloadMaxRateKb", "raceThrottleSharePct", "raceReRankSec", "stallTimeoutSec")) {
            if (!poll.containsKey(k) && j.has(k)) poll.put(k, j.path(k).asText());
        }
        return new ServerConfig(url.replaceAll("/+$", ""), key, embedded, jport, cfgDir.isEmpty() ? null : Path.of(cfgDir), port, data, dl, urls, off, poll);
    }

    private static String or(String... v) {
        for (String s : v) if (s != null && !s.isBlank()) return s;
        return "";
    }
}
