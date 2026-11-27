package com.torrentizer.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.torrentizer.auth.AuthService;
import com.torrentizer.group.GroupManager;
import com.torrentizer.model.SearchResult;
import com.torrentizer.search.FileTypes;
import com.torrentizer.search.IndexerStats;
import com.torrentizer.search.engines.JackettEngine;
import com.torrentizer.search.SearchService;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/** REST API plus static files (classpath /static). The API is behind a login when an {@link AuthService} is set. */
public class WebServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper LENIENT = new ObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final HttpServer server;
    private final SearchService search;
    private final IndexerStats stats;
    private final GroupManager groups;
    private final EventBus events;
    private volatile JackettEngine jackett; // set after construction; null if Jackett is not wired
    private volatile AuthService auth; // null = no login (tests)
    static final String COOKIE = "torrentizer_session";

    private volatile com.torrentizer.ytdlp.YtDlp ytdlp;
    private volatile com.torrentizer.ytdlp.YtDlpDownloads ytdlpDownloads;
    private com.torrentizer.cleanup.Cleanup cleanup() { return new com.torrentizer.cleanup.Cleanup(groups, ytdlpDownloads); }

    public void setYtDlp(com.torrentizer.ytdlp.YtDlp ytdlp, com.torrentizer.ytdlp.YtDlpDownloads downloads) {
        this.ytdlp = ytdlp;
        this.ytdlpDownloads = downloads;
    }

    public void setAuth(AuthService auth) {
        this.auth = auth;
    }

    private volatile com.torrentizer.search.IndexerBlacklist blacklist = new com.torrentizer.search.IndexerBlacklist();

    public void setBlacklist(com.torrentizer.search.IndexerBlacklist b) { this.blacklist = b; }

    public void setJackett(JackettEngine jackett) {
        this.jackett = jackett;
    }

    public WebServer(int port, SearchService search, IndexerStats stats, GroupManager groups, EventBus events) throws IOException {
        this.search = search;
        this.stats = stats;
        this.groups = groups;
        this.events = events;
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
    }

    public WebServer start() {
        server.start();
        return this;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            String method = x.getRequestMethod();
            if (path.startsWith("/api/")) {
                if (gate(x, method, path)) api(x, method, path);
            } else if (method.equals("GET") || method.equals("HEAD")) {
                staticFile(x, path);
            } else {
                json(x, 405, Map.of("error", "method not allowed"));
            }
        } catch (java.util.NoSuchElementException e) {
            json(x, 404, Map.of("error", e.getMessage() == null ? "not found" : e.getMessage()));
        } catch (IllegalStateException e) {
            json(x, 409, Map.of("error", e.getMessage() == null ? "conflict" : e.getMessage()));
        } catch (IllegalArgumentException e) {
            json(x, 400, Map.of("error", e.getMessage() == null ? "bad request" : e.getMessage()));
        } catch (Exception e) {
            json(x, 500, Map.of("error", String.valueOf(e)));
        } finally {
            x.close();
        }
    }

    /**
     * Login check for the API. Returns true when the request may go on. Public: /api/health and /api/auth/*. Everything else needs the
     * session cookie; without it the answer is 401 and "setup": true tells the page that no account exists yet.
     */
    private boolean gate(HttpExchange x, String method, String path) throws IOException {
        AuthService a = auth;
        if (a == null) {
            if (path.equals("/api/auth/status")) { json(x, 200, Map.of("enabled", false, "configured", true, "authenticated", true)); return false; }
            return true;
        }
        if (path.equals("/api/health")) return true;
        if (path.startsWith("/api/auth/")) { authApi(x, a, method, path); return false; }
        if (a.valid(sessionToken(x))) return true;
        json(x, 401, Map.of("error", "login required", "setup", !a.configured()));
        return false;
    }

    /** GET /api/auth/status, POST /api/auth/setup {username, password} (only while no account exists), /login {username, password}, /logout. */
    private void authApi(HttpExchange x, AuthService a, String method, String path) throws IOException {
        boolean post = method.equals("POST");
        switch (path) {
            case "/api/auth/status" -> json(x, 200, Map.of("enabled", true, "configured", a.configured(), "authenticated", a.valid(sessionToken(x))));
            case "/api/auth/setup" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                a.setup(b.path("username").asText(""), b.path("password").asText(""));
                startSession(x, a.login(b.path("username").asText(""), b.path("password").asText(""), client(x)));
                json(x, 200, Map.of("authenticated", true));
            }
            case "/api/auth/login" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                if (!a.configured()) throw new IllegalStateException("no account yet, set one up first");
                JsonNode b = body(x);
                try {
                    startSession(x, a.login(b.path("username").asText(""), b.path("password").asText(""), client(x)));
                    json(x, 200, Map.of("authenticated", true));
                } catch (AuthService.Denied d) {
                    if (d.retryAfterSec > 0) {
                        x.getResponseHeaders().set("Retry-After", String.valueOf(d.retryAfterSec));
                        json(x, 429, Map.of("error", "Too many attempts. Try again in " + d.retryAfterSec + " seconds."));
                    } else json(x, 401, Map.of("error", d.getMessage()));
                }
            }
            case "/api/auth/logout" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                x.getResponseHeaders().add("Set-Cookie", cookie("", 0, x));
                json(x, 200, Map.of("authenticated", false));
            }
            default -> json(x, 404, Map.of("error", "not found"));
        }
    }

    private static String client(HttpExchange x) {
        return x.getRemoteAddress().getAddress().getHostAddress();
    }

    private static String sessionToken(HttpExchange x) {
        for (String h : x.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String part : h.split(";")) {
                String t = part.trim();
                if (t.startsWith(COOKIE + "=")) return t.substring(COOKIE.length() + 1);
            }
        }
        return null;
    }

    private static void startSession(HttpExchange x, String token) {
        x.getResponseHeaders().add("Set-Cookie", cookie(token, AuthService.SESSION_MS / 1000, x));
    }

    private static String cookie(String value, long maxAgeSec, HttpExchange x) {
        boolean https = "https".equalsIgnoreCase(x.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        return COOKIE + "=" + value + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + maxAgeSec + (https ? "; Secure" : "");
    }

    private void api(HttpExchange x, String method, String path) throws Exception {
        if (path.equals("/api/direct") && method.equals("POST")) { directApi(x); return; }
        if (path.startsWith("/api/ytdlp")) { ytdlpApi(x, method, path); return; }
        if (path.startsWith("/api/downloads/")) { downloadsApi(x, method, path); return; }
        if (path.equals("/api/groups") || path.startsWith("/api/groups/")) { groupsApi(x, method, path); return; }
        switch (path) {
            case "/api/health" -> json(x, 200, Map.of("status", "ok"));
            case "/api/filetypes" -> json(x, 200, FileTypes.ALL.stream()
                    .map(g -> Map.of("id", g.id(), "label", g.label(), "extensions", g.extensions())).toList());
            case "/api/indexers" -> json(x, 200, stats.rows());
            case "/api/indexers/blacklist" -> {
                if (method.equals("POST") || method.equals("DELETE")) {
                    String name = body(x).path("name").asText("").trim();
                    if (name.isEmpty()) { json(x, 400, Map.of("error", "name is required")); return; }
                    if (method.equals("POST")) blacklist.add(name); else blacklist.remove(name);
                } else if (!method.equals("GET")) { json(x, 405, Map.of("error", "use GET, POST or DELETE")); return; }
                json(x, 200, blacklist.list());
            }
            case "/api/indexers/reload" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                if (jackett == null) throw new IllegalStateException("Jackett is not configured");
                json(x, 200, Map.of("message", jackett.reloadIndexers()));
            }
            case "/api/search" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                List<String> types = new ArrayList<>();
                for (JsonNode t : b.path("fileTypes")) types.add(t.asText());
                json(x, 200, search.search(new SearchService.Request(b.path("query").asText(""), types,
                        size(b.path("minSize")), size(b.path("maxSize")))));
            }
            case "/api/downloads" -> json(x, 200, groups.downloadViews());
            case "/api/finished" -> json(x, 200, groups.finishedDownloads());
            case "/api/finished/delete" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                var failed = groups.removeFinished(strings(b.path("hashes")), b.path("deleteData").asBoolean(false));
                json(x, 200, Map.of("failed", failed, "finished", groups.finishedDownloads()));
            }
            case "/api/finished/rename" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                json(x, 200, groups.renameFinished(b.path("hash").asText(""), b.path("name").asText("")));
            }
            case "/api/cleanup" -> json(x, 200, cleanup().scan());
            case "/api/cleanup/delete" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                List<String> paths = new ArrayList<>();
                for (JsonNode n : body(x).path("paths")) paths.add(n.asText());
                Map<String, String> failed = cleanup().delete(paths);
                Map<String, Object> r = new java.util.LinkedHashMap<>(cleanup().scan());
                r.put("failed", failed);
                json(x, 200, r);
            }
            case "/api/trackers" -> json(x, 200, groups.trackers());
            case "/api/trackers/enable" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                groups.enableTracker(body(x).path("url").asText(""));
                json(x, 200, groups.trackers());
            }
            case "/api/trackers/clear" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                int n = groups.clearUnusedTrackers();
                json(x, 200, Map.of("cleared", n, "trackers", groups.trackers()));
            }
            case "/api/trackers/recheck" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                int n = groups.recheckAllTrackers();
                json(x, 200, Map.of("rechecked", n, "trackers", groups.trackers()));
            }
            case "/api/shutdown" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                json(x, 200, Map.of("status", "shutting down"));
                Thread t = new Thread(() -> {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) { }
                    System.exit(0);
                }, "shutdown");
                t.start();
            }
            case "/api/db/export" -> {
                byte[] data = JSON.writeValueAsBytes(groups.store().exportAll());
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"torrentizer-export.json\"");
                x.sendResponseHeaders(200, data.length);
                x.getResponseBody().write(data);
            }
            case "/api/db/import" -> {
                if (!method.equals("POST")) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                if (!"import".equals(b.path("confirm").asText())) throw new IllegalArgumentException("type import to confirm");
                groups.store().importAll(b.path("data"));
                json(x, 200, Map.of("status", "imported, shutting down"));
                Thread t = new Thread(() -> {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) { }
                    System.exit(0);
                }, "shutdown");
                t.start();
            }
            case "/api/connections" -> json(x, 200, groups.connections());
            case "/api/settings" -> {
                if (method.equals("POST") || method.equals("PUT")) {
                    JsonNode b = body(x);
                    Map<String, String> changes = new java.util.LinkedHashMap<>();
                    b.fields().forEachRemaining(e -> changes.put(e.getKey(), e.getValue().asText()));
                    if (changes.isEmpty()) throw new IllegalArgumentException("no settings given");
                    json(x, 200, groups.updateSettings(changes));
                } else json(x, 200, groups.settingsMap());
            }
            case "/api/events" -> sse(x);
            default -> json(x, 404, Map.of("error", "not found"));
        }
    }

    private static JsonNode body(HttpExchange x) throws IOException {
        JsonNode b;
        try (InputStream in = x.getRequestBody()) { b = JSON.readTree(in.readAllBytes()); }
        if (b == null || !b.isObject()) throw new IllegalArgumentException("JSON body required");
        return b;
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        for (JsonNode s : n) if (!s.asText("").isBlank()) out.add(s.asText());
        return out;
    }

    private static List<SearchResult> results(JsonNode n) throws IOException {
        List<SearchResult> out = new ArrayList<>();
        for (JsonNode r : n) {
            String name = r.path("name").asText("");
            out.add(new SearchResult(name, r.path("infoHash").asText(null), r.path("magnet").asText(null), r.path("torrentUrl").asText(null),
                    r.path("seeders").asInt(-1), r.path("leechers").asInt(-1), r.path("sizeBytes").asLong(0), r.path("source").asText(""), -1,
                    r.path("kind").asText("unknown"), null, LENIENT.convertValue(r.path("trackers"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                    r.path("category").asText(null)));
        }
        return out;
    }

    /**
     * POST /api/downloads/{hash}/cancel with {"deleteData": bool}: stops the download, drops its candidate and starts the next best.
     * POST /api/downloads/delete with {"hashes": [...], "deleteData": bool}: the same for several downloads.
     */
    private void downloadsApi(HttpExchange x, String method, String path) throws Exception {
        String[] p = path.substring("/api/downloads/".length()).split("/");
        if (p.length == 1 && p[0].equals("delete") && method.equals("POST")) {
            JsonNode b = body(x);
            var failed = groups.cancelDownloads(strings(b.path("hashes")), b.path("deleteData").asBoolean(false));
            json(x, 200, Map.of("failed", failed, "downloads", groups.downloadViews()));
        } else if (p.length == 2 && p[1].equals("cancel") && method.equals("POST")) {
            groups.cancelDownload(p[0], body(x).path("deleteData").asBoolean(false));
            json(x, 200, groups.downloadViews());
        } else json(x, 404, Map.of("error", "not found"));
    }

    /**
     * GET /api/ytdlp (status), POST /api/ytdlp/install (install or reinstall the latest portable copy), POST /api/ytdlp/search {query, limit},
     * GET|POST /api/ytdlp/downloads {url, title}, POST /api/ytdlp/downloads/{id}/cancel, POST /api/ytdlp/downloads/clear.
     */
    private void ytdlpApi(HttpExchange x, String method, String path) throws Exception {
        var yt = ytdlp;
        var dl = ytdlpDownloads;
        if (yt == null || dl == null) throw new IllegalStateException("yt-dlp is not configured");
        String sub = path.substring("/api/ytdlp".length());
        boolean post = method.equals("POST");
        switch (sub) {
            case "", "/" -> json(x, 200, yt.status());
            case "/install" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                yt.install();
                json(x, 200, yt.status());
            }
            case "/search" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                json(x, 200, yt.search(b.path("query").asText(""), b.path("limit").asInt(20), Math.max(0, b.path("minDurationSec").asLong(0))));
            }
            case "/formats" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                json(x, 200, yt.formats(body(x).path("url").asText("")));
            }
            case "/downloads" -> {
                if (post) {
                    JsonNode b = body(x);
                    json(x, 201, dl.add(b.path("url").asText(""), b.path("title").asText(null), b.path("format").asText(null), b.path("name").asText(null)).view());
                } else json(x, 200, Map.of("downloads", dl.list(), "dir", dl.outDir().toString()));
            }
            case "/downloads/delete" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                JsonNode b = body(x);
                List<String> ids = new ArrayList<>();
                for (JsonNode i : b.path("ids")) ids.add(i.asText());
                Map<String, String> failed = dl.delete(ids, b.path("deleteData").asBoolean(false));
                json(x, 200, Map.of("downloads", dl.list(), "dir", dl.outDir().toString(), "failed", failed));
            }
            case "/downloads/clear" -> {
                if (!post) { json(x, 405, Map.of("error", "use POST")); return; }
                dl.clearFinished();
                json(x, 200, Map.of("downloads", dl.list(), "dir", dl.outDir().toString()));
            }
            default -> {
                String[] p = sub.split("/");
                if (post && p.length == 4 && p[1].equals("downloads") && p[3].equals("rename")) {
                    json(x, 200, dl.rename(p[2], body(x).path("name").asText("")).view());
                } else if (post && p.length == 4 && p[1].equals("downloads") && p[3].equals("retry")) {
                    json(x, 200, dl.retry(p[2]).view());
                } else if (post && p.length == 4 && p[1].equals("downloads") && p[3].equals("cancel")) {
                    dl.cancel(p[2]);
                    json(x, 200, Map.of("downloads", dl.list(), "dir", dl.outDir().toString()));
                } else json(x, 404, Map.of("error", "not found"));
            }
        }
    }

    /**
     * POST /api/direct {url, name}: a magnet link, .torrent URL or uploaded torrent (base64 "torrent") becomes a group with that one torrent, or a candidate of the group "groupId" when given; any other http(s) or ftp link
     * is downloaded as a plain file. name (optional) replaces the file name without its extension.
     */
    private void directApi(HttpExchange x) throws Exception {
        JsonNode b = body(x);
        String url = b.path("url").asText("").trim();
        String name = b.path("name").asText("").trim();
        String upload = b.path("torrent").asText("");
        if (url.isEmpty() && upload.isEmpty()) throw new IllegalArgumentException("a link or a torrent file is required");
        if (!upload.isEmpty() || DirectLinks.isMagnet(url) || DirectLinks.isTorrentUrl(url)) {
            SearchResult r;
            if (!upload.isEmpty()) {
                try { r = DirectLinks.fromTorrentFile(java.util.Base64.getDecoder().decode(upload)); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("not a valid torrent file"); }
            } else r = DirectLinks.isMagnet(url) ? DirectLinks.fromMagnet(url) : DirectLinks.fromTorrentUrl(url);
            String groupId = b.path("groupId").asText("");
            var res = groupId.isEmpty() ? groups.create(name.isEmpty() ? null : name, "", List.of(), null, null, List.of(r), !name.isEmpty())
                    : groups.addCandidates(groupId, List.of(r));
            Map<String, Object> out = new java.util.LinkedHashMap<>(groups.detail(res.group().id));
            out.put("skipped", res.skipped());
            json(x, 201, Map.of("kind", "torrent", "group", out));
        } else {
            var dl = ytdlpDownloads;
            if (dl == null) throw new IllegalStateException("downloads are not configured");
            json(x, 201, Map.of("kind", "file", "download", dl.addDirect(url, name.isEmpty() ? null : name).view()));
        }
    }

    /** /api/groups, /api/groups/{id}, .../cancel, .../candidates, .../candidates/{hash}/drop|promote|unpromote */
    private void groupsApi(HttpExchange x, String method, String path) throws Exception {
        String[] p = path.substring("/api/groups".length()).split("/");
        // p[0] is "" ; p[1]=id, p[2]=cancel|candidates, p[3]=hash, p[4]=action
        if (p.length <= 1) {
            if (method.equals("GET")) { json(x, 200, groups.list()); return; }
            if (!method.equals("POST")) { json(x, 405, Map.of("error", "method not allowed")); return; }
            JsonNode b = body(x);
            List<String> types = new ArrayList<>();
            for (JsonNode t : b.path("fileTypes")) types.add(t.asText());
            var res = groups.create(b.path("name").asText(null), b.path("query").asText(""), types, size(b.path("minSize")), size(b.path("maxSize")),
                    results(b.path("results")), b.path("renameFile").asBoolean(false));
            Map<String, Object> out = new java.util.LinkedHashMap<>(groups.detail(res.group().id));
            out.put("skipped", res.skipped());
            json(x, 201, out);
            return;
        }
        String id = p[1];
        if (p.length == 2 && id.equals("delete") && method.equals("POST")) {
            JsonNode b = body(x);
            var failed = groups.delete(strings(b.path("ids")), b.path("deleteData").asBoolean(false));
            json(x, 200, Map.of("failed", failed, "groups", groups.list()));
        } else if (p.length == 2 && (id.equals("update") || id.equals("recheck")) && method.equals("POST")) {
            // bulk: each group on its own, so one that cannot take it (not active, already updating, gone) does not stop the others
            boolean update = id.equals("update");
            List<String> done = new ArrayList<>();
            Map<String, String> failed = new java.util.LinkedHashMap<>();
            for (String gid : strings(body(x).path("ids"))) {
                try {
                    if (update) {
                        groups.update(gid, req -> {
                            try { return search.search(req).results(); } catch (Exception e) { throw new RuntimeException(e); }
                        });
                    } else groups.recheck(gid);
                    done.add(gid);
                } catch (java.util.NoSuchElementException | IllegalStateException e) {
                    failed.put(gid, e.getMessage() == null ? e.toString() : e.getMessage());
                }
            }
            json(x, 200, Map.of("done", done, "failed", failed, "groups", groups.list()));
        } else if (p.length == 2) {
            if (!method.equals("GET")) { json(x, 405, Map.of("error", "method not allowed")); return; }
            json(x, 200, groups.detail(id));
        } else if (p.length == 3 && p[2].equals("cancel") && method.equals("POST")) {
            JsonNode b = body(x);
            groups.cancel(id, b.path("deleteData").asBoolean(false));
            json(x, 200, groups.detail(id));
        } else if (p.length == 3 && p[2].equals("recheck") && method.equals("POST")) {
            groups.recheck(id);
            json(x, 200, groups.detail(id));
        } else if (p.length == 3 && p[2].equals("update") && method.equals("POST")) {
            groups.update(id, req -> {
                try { return search.search(req).results(); } catch (Exception e) { throw new RuntimeException(e); }
            });
            json(x, 202, groups.detail(id));
        } else if (p.length == 3 && p[2].equals("remove") && method.equals("POST")) {
            groups.remove(id);
            json(x, 200, groups.list());
        } else if (p.length == 3 && p[2].equals("candidates") && method.equals("POST")) {
            var res = groups.addCandidates(id, results(body(x).path("results")));
            Map<String, Object> out = new java.util.LinkedHashMap<>(groups.detail(id));
            out.put("skipped", res.skipped());
            json(x, 200, out);
        } else if (p.length == 5 && p[2].equals("candidates") && method.equals("POST") && p[4].equals("drop")) {
            groups.drop(id, p[3]);
            json(x, 200, groups.detail(id));
        } else if (p.length == 5 && p[2].equals("candidates") && method.equals("POST") && p[4].equals("promote")) {
            groups.promote(id, p[3]);
            json(x, 200, groups.detail(id));
        } else if (p.length == 5 && p[2].equals("candidates") && method.equals("POST") && p[4].equals("unpromote")) {
            groups.unpromote(id, p[3]);
            json(x, 200, groups.detail(id));
        } else json(x, 404, Map.of("error", "not found"));
    }

    /** Server-sent events: every bus event as "event: type / data: json", with a comment heartbeat every 15 s. */
    private void sse(HttpExchange x) throws IOException {
        x.getResponseHeaders().set("Content-Type", "text/event-stream");
        x.getResponseHeaders().set("Cache-Control", "no-cache");
        x.sendResponseHeaders(200, 0);
        var out = x.getResponseBody();
        try (var sub = events.subscribe()) {
            out.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            while (true) {
                EventBus.Event e = sub.queue.poll(15, java.util.concurrent.TimeUnit.SECONDS);
                String msg = e == null ? ": ping\n\n" : "event: " + e.type() + "\ndata: " + JSON.writeValueAsString(e.data()) + "\n\n";
                out.write(msg.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) { /* client went away */ }
    }

    static SearchService.Size size(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode() || !n.hasNonNull("value") || n.get("value").asText().isBlank()) return null;
        double v = n.get("value").asDouble(Double.NaN);
        if (Double.isNaN(v) || v < 0) throw new IllegalArgumentException("invalid size value");
        String unit = n.path("unit").asText("MB").toUpperCase();
        if (!unit.equals("MB") && !unit.equals("GB")) throw new IllegalArgumentException("size unit must be MB or GB");
        return new SearchService.Size(v, unit);
    }

    private void staticFile(HttpExchange x, String path) throws IOException {
        if (path.equals("/")) path = "/index.html";
        if (path.contains("..") || path.contains("\\")) { json(x, 400, Map.of("error", "bad path")); return; }
        try (InputStream in = WebServer.class.getResourceAsStream("/static" + path)) {
            if (in == null) { json(x, 404, Map.of("error", "not found")); return; }
            byte[] data = in.readAllBytes();
            x.getResponseHeaders().set("Content-Type", contentType(path));
            boolean head = x.getRequestMethod().equals("HEAD");
            x.sendResponseHeaders(200, head ? -1 : data.length);
            if (!head) x.getResponseBody().write(data);
        }
    }

    static String contentType(String p) {
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private void json(HttpExchange x, int status, Object body) throws IOException {
        byte[] data = JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(status, data.length);
        x.getResponseBody().write(data);
    }
}
