package com.torrentizer.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.torrentizer.group.*;
import com.torrentizer.poll.TrackerHealth;
import com.torrentizer.search.IndexerStats;
import com.torrentizer.search.SearchService;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** What survives a restart: groups, candidates and their state changes, tracker health, indexer stats and settings. */
public final class Store {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Db db;

    public Store(Db db) {
        this.db = db;
    }

    public Db db() { return db; }

    // ---- export / import of the whole database

    /** Tables left out of export and import: the login must survive an import and its hashes should not leak. */
    private static final Set<String> BACKUP_SKIP = Set.of("auth");
    public static final int BACKUP_VERSION = 1;

    private static List<String> backupTables(Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        try (var st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) if (!BACKUP_SKIP.contains(rs.getString(1))) out.add(rs.getString(1));
        }
        return out;
    }

    /** Every row of every table as JSON: {version, tables:{name:{columns:[..], rows:[[..]]}}}; blobs are {"$b64": "..."}. */
    public ObjectNode exportAll() {
        return db.read(c -> {
            ObjectNode root = JSON.createObjectNode();
            root.put("version", BACKUP_VERSION);
            ObjectNode tables = root.putObject("tables");
            for (String t : backupTables(c)) {
                ObjectNode tn = tables.putObject(t);
                var cols = tn.putArray("columns");
                var rows = tn.putArray("rows");
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM \"" + t + "\"")) {
                    int n = rs.getMetaData().getColumnCount();
                    for (int i = 1; i <= n; i++) cols.add(rs.getMetaData().getColumnName(i));
                    while (rs.next()) {
                        var row = rows.addArray();
                        for (int i = 1; i <= n; i++) {
                            Object v = rs.getObject(i);
                            if (v == null) row.addNull();
                            else if (v instanceof byte[] b) row.addObject().put("$b64", Base64.getEncoder().encodeToString(b));
                            else if (v instanceof Integer || v instanceof Long) row.add(((Number) v).longValue());
                            else if (v instanceof Number d) row.add(d.doubleValue());
                            else row.add(v.toString());
                        }
                    }
                }
            }
            return root;
        });
    }

    /** Replaces everything (except the login) with the exported data, atomically; throws IllegalArgumentException on a malformed file. */
    public void importAll(JsonNode root) {
        JsonNode tables = root.path("tables");
        if (root.path("version").asInt(-1) != BACKUP_VERSION || !tables.isObject()) throw new IllegalArgumentException("not a torrentizer export");
        db.write(c -> {
            Set<String> known = new HashSet<>(backupTables(c));
            for (var it = tables.fieldNames(); it.hasNext(); ) {
                String t = it.next();
                if (!known.contains(t)) throw new IllegalArgumentException("unknown table: " + t);
            }
            for (String t : known) try (var st = c.createStatement()) { st.executeUpdate("DELETE FROM \"" + t + "\""); }
            try (var st = c.createStatement()) { st.executeUpdate("DELETE FROM sqlite_sequence WHERE name IN ('state_changes')"); } catch (SQLException ignored) { }
            for (String t : known) {
                JsonNode tn = tables.get(t);
                if (tn == null) continue;
                Set<String> real = new HashSet<>();
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + t + "\")")) { while (rs.next()) real.add(rs.getString("name")); }
                List<String> cols = new ArrayList<>();
                for (JsonNode n : tn.path("columns")) {
                    if (!real.contains(n.asText())) throw new IllegalArgumentException("unknown column " + t + "." + n.asText());
                    cols.add(n.asText());
                }
                if (cols.isEmpty()) continue;
                String sql = "INSERT INTO \"" + t + "\"(\"" + String.join("\",\"", cols) + "\") VALUES(" + "?,".repeat(cols.size() - 1) + "?)";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    for (JsonNode row : tn.path("rows")) {
                        if (row.size() != cols.size()) throw new IllegalArgumentException("bad row in " + t);
                        for (int i = 0; i < cols.size(); i++) {
                            JsonNode v = row.get(i);
                            if (v.isNull()) ps.setObject(i + 1, null);
                            else if (v.isObject() && v.has("$b64")) ps.setBytes(i + 1, Base64.getDecoder().decode(v.get("$b64").asText()));
                            else if (v.isIntegralNumber()) ps.setLong(i + 1, v.asLong());
                            else if (v.isNumber()) ps.setDouble(i + 1, v.asDouble());
                            else ps.setString(i + 1, v.asText());
                        }
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
        }).join();
    }

    // ---- groups and candidates

    public CompletableFuture<Void> insertGroup(Group g) {
        String filters = filtersJson(g);
        List<Candidate> cs;
        synchronized (g) { cs = new ArrayList<>(g.candidates.values()); }
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO content_groups(id,name,query,filters,state,delete_data,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)")) {
                ps.setString(1, g.id); ps.setString(2, g.name); ps.setString(3, g.query); ps.setString(4, filters);
                ps.setString(5, g.state.name()); ps.setInt(6, g.deleteData ? 1 : 0); ps.setLong(7, g.createdAt); ps.setLong(8, g.createdAt);
                ps.executeUpdate();
            }
            for (Candidate cand : cs) upsertCandidate(c, g.id, cand);
        });
    }

    public CompletableFuture<Void> setGroupState(String id, GroupState state, boolean deleteData, long now) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE content_groups SET state=?, delete_data=?, updated_at=? WHERE id=?")) {
                ps.setString(1, state.name()); ps.setInt(2, deleteData ? 1 : 0); ps.setLong(3, now); ps.setString(4, id);
                ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<Void> saveCandidate(String groupId, Candidate cand) {
        return db.write(c -> upsertCandidate(c, groupId, cand));
    }

    private static void upsertCandidate(Connection c, String groupId, Candidate k) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO candidates(group_id,hash,name,magnet,source,size_bytes,trackers,state,"
                + "promoted,added_at,expires_at,last_peer_at,seeders,leechers,reject_reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, groupId); ps.setString(2, k.hash); ps.setString(3, k.name); ps.setString(4, k.magnet); ps.setString(5, k.source);
            ps.setLong(6, k.sizeBytes); ps.setString(7, toJson(k.trackers)); ps.setString(8, (k.state == CandidateState.READY ? CandidateState.ALIVE : k.state).name());
            // READY is not persisted: it is re-proven after a restart
            ps.setInt(9, k.promoted ? 1 : 0);
            ps.setLong(10, k.addedAt); ps.setLong(11, k.expiresAt); ps.setLong(12, k.watch.lastPeerAt()); ps.setInt(13, k.seeders); ps.setInt(14, k.leechers); ps.setString(15, k.rejectReason);
            ps.executeUpdate();
        }
    }

    public CompletableFuture<Void> logChange(String groupId, String hash, String from, String to, String note, long at) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO state_changes(group_id,hash,at,from_state,to_state,note) VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, groupId); ps.setString(2, hash); ps.setLong(3, at); ps.setString(4, from); ps.setString(5, to); ps.setString(6, note);
                ps.executeUpdate();
            }
        });
    }

    /** A download that completed and verified: kept so the Finished tab survives restarts. */
    public CompletableFuture<Void> saveFinished(String groupId, String hash, String name, long sizeBytes, String path, long at) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO finished_downloads(hash,group_id,name,size_bytes,path,completed_at) VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, hash); ps.setString(2, groupId); ps.setString(3, name); ps.setLong(4, sizeBytes); ps.setString(5, path); ps.setLong(6, at);
                ps.executeUpdate();
            }
        });
    }

    /** Finished downloads, newest first. */
    public List<Map<String, Object>> finished() {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT f.hash,f.group_id,g.name,f.name,f.size_bytes,f.path,f.completed_at "
                    + "FROM finished_downloads f LEFT JOIN content_groups g ON g.id=f.group_id ORDER BY f.completed_at DESC")) {
                List<Map<String, Object>> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("hash", rs.getString(1)); m.put("groupId", rs.getString(2)); m.put("groupName", rs.getString(3));
                        m.put("name", rs.getString(4)); m.put("sizeBytes", rs.getLong(5)); m.put("path", rs.getString(6));
                        m.put("completedAt", rs.getLong(7));
                        out.add(m);
                    }
                }
                return out;
            }
        });
    }

    /** The finished downloads of one group: hash and path. */
    public List<Map<String, Object>> finishedOf(String groupId) {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT hash,path FROM finished_downloads WHERE group_id=?")) {
                ps.setString(1, groupId);
                List<Map<String, Object>> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("hash", rs.getString(1)); m.put("path", rs.getString(2));
                        out.add(m);
                    }
                }
                return out;
            }
        });
    }

    public CompletableFuture<Void> renameFinished(String hash, String name, String path) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE finished_downloads SET name=?, path=? WHERE hash=?")) {
                ps.setString(1, name); ps.setString(2, path); ps.setString(3, hash);
                ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<Void> deleteFinished(String hash) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM finished_downloads WHERE hash=?")) { ps.setString(1, hash); ps.executeUpdate(); }
        });
    }

    public CompletableFuture<Void> setFinishedPath(String hash, String path) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE finished_downloads SET path=? WHERE hash=?")) {
                ps.setString(1, path); ps.setString(2, hash);
                ps.executeUpdate();
            }
        });
    }

    /** Removes a group with its candidates and history. Its finished downloads stay in the Finished tab. */
    public CompletableFuture<Void> deleteGroup(String id) {
        return db.write(c -> {
            for (String sql : List.of("DELETE FROM state_changes WHERE group_id=?", "DELETE FROM candidates WHERE group_id=?",
                    "DELETE FROM content_groups WHERE id=?")) {
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
            }
        });
    }

    /** Most recent state changes of a group, newest first. */
    public List<Map<String, Object>> changes(String groupId, int limit) {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT hash,at,from_state,to_state,note FROM state_changes WHERE group_id=? ORDER BY id DESC LIMIT ?")) {
                ps.setString(1, groupId); ps.setInt(2, limit);
                List<Map<String, Object>> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("hash", rs.getString(1)); m.put("at", rs.getLong(2)); m.put("from", rs.getString(3));
                        m.put("to", rs.getString(4)); m.put("note", rs.getString(5));
                        out.add(m);
                    }
                }
                return out;
            }
        });
    }

    /** All groups with their candidates, oldest group first. */
    public List<Group> loadGroups() {
        return db.read(c -> {
            Map<String, Group> groups = new LinkedHashMap<>();
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT id,name,query,filters,state,delete_data,created_at FROM content_groups ORDER BY created_at, id")) {
                while (rs.next()) {
                    JsonNode f = JSON.readTree(rs.getString(4));
                    List<String> types = new ArrayList<>();
                    f.path("fileTypes").forEach(n -> types.add(n.asText()));
                    Group g = new Group(rs.getString(1), rs.getString(2), rs.getString(3), types, size(f.path("minSize")), size(f.path("maxSize")),
                            GroupState.valueOf(rs.getString(5)), rs.getInt(6) != 0, rs.getLong(7));
                    g.renameFile = f.path("renameFile").asBoolean(false);
                    groups.put(g.id, g);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new SQLException(e);
            }
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT group_id,hash,name,magnet,source,size_bytes,trackers,state,promoted,added_at,expires_at,last_peer_at,seeders,leechers,reject_reason "
                            + "FROM candidates ORDER BY added_at, hash")) {
                while (rs.next()) {
                    Group g = groups.get(rs.getString(1));
                    if (g == null) continue;
                    List<String> trackers = new ArrayList<>();
                    try { JSON.readTree(rs.getString(7)).forEach(n -> trackers.add(n.asText())); } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {}
                    g.candidates.put(rs.getString(2), new Candidate(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6),
                            trackers, CandidateState.valueOf(rs.getString(8)), rs.getInt(9) != 0, rs.getLong(10), rs.getLong(11), rs.getLong(12),
                            rs.getInt(13), rs.getInt(14), rs.getString(15)));
                }
            }
            return new ArrayList<>(groups.values());
        });
    }

    // ---- tracker health

    public CompletableFuture<Void> saveTrackerHealth(String url, TrackerHealth.Snapshot s) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO tracker_health(url,state,failures,next_attempt_at,last_ok_at,last_error) VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, url); ps.setString(2, s.state().name()); ps.setInt(3, s.failures()); ps.setLong(4, s.nextAttemptAt());
                ps.setLong(5, s.lastOkAt()); ps.setString(6, s.lastError());
                ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<Void> deleteTrackerHealth(String url) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM tracker_health WHERE url=?")) {
                ps.setString(1, url);
                ps.executeUpdate();
            }
        });
    }

    public Map<String, TrackerHealth.Snapshot> loadTrackerHealth() {
        return db.read(c -> {
            Map<String, TrackerHealth.Snapshot> out = new HashMap<>();
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT url,state,failures,next_attempt_at,last_ok_at,last_error FROM tracker_health")) {
                while (rs.next()) out.put(rs.getString(1), new TrackerHealth.Snapshot(TrackerHealth.State.valueOf(rs.getString(2)), rs.getInt(3),
                        rs.getLong(4), rs.getLong(5), rs.getString(6)));
            }
            return out;
        });
    }

    // ---- indexer stats

    public CompletableFuture<Void> saveIndexer(IndexerStats.Row r) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO indexer_stats(name,requests,failures,total_ms,last_error) VALUES(?,?,?,?,?)")) {
                ps.setString(1, r.name()); ps.setLong(2, r.requests()); ps.setLong(3, r.failures()); ps.setLong(4, r.avgMs() * r.requests()); ps.setString(5, r.lastError());
                ps.executeUpdate();
            }
        });
    }

    public List<IndexerStats.Row> loadIndexers() {
        return db.read(c -> {
            List<IndexerStats.Row> out = new ArrayList<>();
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT name,requests,failures,total_ms,last_error FROM indexer_stats")) {
                while (rs.next()) {
                    long req = rs.getLong(2);
                    out.add(new IndexerStats.Row(rs.getString(1), req, rs.getLong(3), req == 0 ? 0 : rs.getLong(4) / req, rs.getString(5)));
                }
            }
            return out;
        });
    }

    // ---- settings

    // ---- video (yt-dlp) downloads, kept as one JSON document each

    public CompletableFuture<Void> saveYt(String id, long createdAt, String json) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO yt_downloads(id,created_at,data) VALUES(?,?,?)")) {
                ps.setString(1, id); ps.setLong(2, createdAt); ps.setString(3, json);
                ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<Void> deleteYt(String id) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM yt_downloads WHERE id=?")) { ps.setString(1, id); ps.executeUpdate(); }
        });
    }

    public List<String> loadYt() {
        return db.read(c -> {
            List<String> out = new ArrayList<>();
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT data FROM yt_downloads ORDER BY created_at")) {
                while (rs.next()) out.add(rs.getString(1));
            }
            return out;
        });
    }

    public Map<String, String> loadSettings() {
        return db.read(c -> {
            Map<String, String> out = new LinkedHashMap<>();
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT key,value FROM settings")) {
                while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            }
            return out;
        });
    }

    public CompletableFuture<Void> saveSettings(Map<String, String> m) {
        Map<String, String> copy = new LinkedHashMap<>(m);
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)")) {
                for (var e : copy.entrySet()) {
                    ps.setString(1, e.getKey()); ps.setString(2, e.getValue());
                    ps.executeUpdate();
                }
            }
        });
    }

    // ---- login credentials (a single account)

    /** The stored account: PBKDF2 hash of the password plus the secret that signs session cookies. */
    public record AuthRow(String username, byte[] salt, byte[] hash, int iterations, byte[] secret) {}

    public java.util.Optional<AuthRow> loadAuth() {
        return db.read(c -> {
            try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT username,salt,hash,iterations,secret FROM auth WHERE id=1")) {
                return rs.next() ? java.util.Optional.of(new AuthRow(rs.getString(1), rs.getBytes(2), rs.getBytes(3), rs.getInt(4), rs.getBytes(5)))
                        : java.util.Optional.<AuthRow>empty();
            }
        });
    }

    /** Stores the account only if there is none yet (also across processes). Returns false when one already exists. */
    public boolean saveAuthIfAbsent(AuthRow r, long now) {
        java.util.concurrent.atomic.AtomicBoolean inserted = new java.util.concurrent.atomic.AtomicBoolean();
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT OR IGNORE INTO auth(id,username,salt,hash,iterations,secret,created_at) VALUES(1,?,?,?,?,?,?)")) {
                ps.setString(1, r.username()); ps.setBytes(2, r.salt()); ps.setBytes(3, r.hash());
                ps.setInt(4, r.iterations()); ps.setBytes(5, r.secret()); ps.setLong(6, now);
                inserted.set(ps.executeUpdate() == 1);
            }
        }).join();
        return inserted.get();
    }

    /** Removes the account; the next visit to the web UI asks for a new one. */
    public void clearAuth() {
        db.write(c -> { try (var st = c.createStatement()) { st.executeUpdate("DELETE FROM auth"); } }).join();
    }

    // ---- download progress

    /** Saves the bitfield (wire order) of verified pieces of a download. */
    public CompletableFuture<Void> saveProgress(String hash, byte[] verifiedBits, long now) {
        byte[] copy = verifiedBits.clone();
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO download_progress(hash,verified,updated_at) VALUES(?,?,?)")) {
                ps.setString(1, hash); ps.setBytes(2, copy); ps.setLong(3, now);
                ps.executeUpdate();
            }
        });
    }

    /** The saved verified-pieces bitfield, or null. */
    public byte[] loadProgress(String hash) {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT verified FROM download_progress WHERE hash=?")) {
                ps.setString(1, hash);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getBytes(1) : null; }
            }
        });
    }

    public CompletableFuture<Void> deleteProgress(String hash) {
        return db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM download_progress WHERE hash=?")) {
                ps.setString(1, hash);
                ps.executeUpdate();
            }
        });
    }

    // ---- helpers

    private static String filtersJson(Group g) {
        ObjectNode n = JSON.createObjectNode();
        n.set("fileTypes", JSON.valueToTree(g.fileTypes));
        if (g.minSize != null) n.set("minSize", JSON.valueToTree(g.minSize));
        if (g.maxSize != null) n.set("maxSize", JSON.valueToTree(g.maxSize));
        n.put("renameFile", g.renameFile);
        return n.toString();
    }

    private static SearchService.Size size(JsonNode n) {
        return n.isObject() ? new SearchService.Size(n.path("value").asDouble(), n.path("unit").asText("MB")) : null;
    }

    private static String toJson(Object o) {
        try { return JSON.writeValueAsString(o); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
