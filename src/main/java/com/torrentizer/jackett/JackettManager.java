package com.torrentizer.jackett;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Runs a private, portable Jackett inside {home}: the release is downloaded into {home}/bin and uses its own data
 * folder {home}/data, so nothing outside {home} is installed or touched. Listens on localhost only. The process is
 * stopped on {@link #stop()}.
 */
public class JackettManager {
    public record Info(String baseUrl, String apiKey) {}

    /** Used only when Jackett's config folder has no API key. Jackett must be configured with the same key to accept it. */
    public static final String DEFAULT_API_KEY = "1234567890A";

    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private final Path home;
    private final int port;
    private final String base;
    private volatile Process owned;

    public JackettManager(Path home, int port) {
        this.home = home;
        this.port = port;
        this.base = "http://127.0.0.1:" + port;
    }

    private Path binDir() { return home.resolve("bin"); }
    private Path dataDir() { return home.resolve("data"); }

    public CompletableFuture<Optional<Info>> startAsync() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return Optional.of(start());
            } catch (Exception e) {
                System.err.println("Embedded Jackett unavailable: " + e);
                return Optional.<Info>empty();
            }
        });
    }

    /** Installs (first run only), configures and starts the portable Jackett, then adds the public indexers. */
    Info start() throws Exception {
        String os = System.getProperty("os.name");
        Path bin = JackettInstaller.findBinary(binDir(), os);
        if (bin == null) {
            System.err.println("Downloading portable Jackett to " + home + " ...");
            JackettInstaller.install(binDir());
            bin = JackettInstaller.findBinary(binDir(), os);
            if (bin == null) throw new IOException("Jackett binary not found after install");
        }
        String key = prepareConfig();
        if (!ping()) {
            owned = new ProcessBuilder(bin.toString(), "--DataFolder", dataDir().toString(), "--NoUpdates", "--NoRestart")
                    .directory(bin.getParent().toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            boolean up = false;
            for (int i = 0; i < 90 && !up && owned.isAlive(); i++) {
                Thread.sleep(1000);
                up = ping();
            }
            if (!up) { stop(); throw new IOException("Jackett did not come up on " + base); }
        }
        try { addPublicIndexers(key); }
        catch (Exception e) { System.err.println("Could not auto-add Jackett indexers: " + e.getMessage()); }
        return new Info(base, key);
    }

    /** Writes {data}/ServerConfig.json on first use (own API key, own port); returns the API key. */
    String prepareConfig() throws IOException {
        Path cfg = dataDir().resolve("ServerConfig.json");
        ObjectMapper om = new ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode n = Files.exists(cfg) && om.readTree(Files.readString(cfg)) instanceof
                com.fasterxml.jackson.databind.node.ObjectNode o ? o : om.createObjectNode();
        String key = n.path("APIKey").asText("");
        if (key.isEmpty()) {
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 32; i++) sb.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
            key = sb.toString();
            n.put("APIKey", key);
        }
        n.put("Port", port);
        n.put("AllowExternal", false);
        Files.createDirectories(dataDir());
        Files.writeString(cfg, om.writerWithDefaultPrettyPrinter().writeValueAsString(n));
        return key;
    }

    /** Reads the API key of an existing Jackett config dir (e.g. the volume of a Jackett container); null if absent. */
    public static String readApiKey(Path configDir) {
        for (Path f : new Path[]{configDir.resolve("ServerConfig.json"), configDir.resolve("Jackett").resolve("ServerConfig.json")}) {
            try {
                if (!Files.isRegularFile(f)) continue;
                String k = new ObjectMapper().readTree(Files.readString(f)).path("APIKey").asText("");
                if (!k.isEmpty()) return k;
            } catch (IOException ignored) { }
        }
        return null;
    }

    private static final String DEFS_API =
            "https://api.github.com/repos/Jackett/Jackett/contents/src/Jackett.Common/Definitions";

    /**
     * Downloads indexer definitions (YAML) from Jackett's GitHub repo that this Jackett does not know yet into
     * {data}/cardigann/definitions. Jackett loads them the next time it starts.
     * @return the ids downloaded
     */
    public List<String> downloadMissingDefinitions(Info info) throws Exception {
        Path dir = dataDir();
        if (dir == null) throw new IOException("cannot locate Jackett's data folder");
        dir = dir.resolve("cardigann").resolve("definitions");
        Files.createDirectories(dir);
        java.util.Set<String> known = new java.util.HashSet<>();
        for (Idx i : listIndexers(info)) known.add(i.id());
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10)).build();
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(DEFS_API)).header("User-Agent", "torrentizer")
                .header("Accept", "application/vnd.github+json").timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("GitHub answered HTTP " + r.statusCode());
        List<String> got = new ArrayList<>();
        for (JsonNode f : new ObjectMapper().readTree(r.body())) {
            String name = f.path("name").asText();
            if (!name.endsWith(".yml")) continue;
            String id = name.substring(0, name.length() - 4);
            if (known.contains(id) || Files.exists(dir.resolve(name))) continue;
            String dl = f.path("download_url").asText(null);
            if (dl == null) continue;
            HttpResponse<byte[]> d = c.send(HttpRequest.newBuilder(URI.create(dl)).header("User-Agent", "torrentizer")
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (d.statusCode() == 200) { Files.write(dir.resolve(name), d.body()); got.add(id); }
        }
        return got;
    }

    /** Jackett's admin API needs the session cookie handed out by the dashboard; ?apikey= is ignored there. */
    static HttpClient session(String base) throws IOException, InterruptedException {
        HttpClient c = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(5)).build();
        c.send(HttpRequest.newBuilder(URI.create(base + "/UI/Dashboard")).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        return c;
    }

    public record Idx(String id, String name, String type, boolean configured) {}

    /** Every indexer Jackett knows (configured or not). */
    public static List<Idx> listIndexers(Info info) throws Exception {
        HttpClient c = session(info.baseUrl());
        JsonNode all = new ObjectMapper().readTree(get(c, info.baseUrl() + "/api/v2.0/indexers"));
        List<Idx> out = new ArrayList<>();
        for (JsonNode n : all) out.add(new Idx(n.path("id").asText(), n.path("name").asText(), n.path("type").asText(),
                n.path("configured").asBoolean(false)));
        return out;
    }

    /** Adds every public indexer (no login needed) that Jackett knows but has not configured yet. */
    void addPublicIndexers(String key) throws Exception {
        addPublicIndexers(base, key);
    }

    /**
     * Same as above for any Jackett at {@code base} (embedded or external container).
     * @return {added, found}: how many were added out of how many public indexers were missing
     */
    public static int[] addPublicIndexers(String base, String key) throws Exception {
        HttpClient c = session(base);
        ObjectMapper om = new ObjectMapper();
        String api = base + "/api/v2.0/indexers";
        java.util.Set<String> have = new java.util.HashSet<>();
        for (JsonNode n : om.readTree(get(c, api + "?configured=true&apikey=" + key))) have.add(n.path("id").asText());
        JsonNode all = om.readTree(get(c, api + "?configured=false&apikey=" + key));
        List<String> ids = new ArrayList<>();
        for (JsonNode n : all) if ("public".equals(n.path("type").asText()) && !have.contains(n.path("id").asText())) ids.add(n.path("id").asText());
        if (ids.isEmpty()) return new int[] {0, 0};
        System.err.println("Jackett: adding " + ids.size() + " new public indexer(s)...");
        java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        try (var ex = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            for (String id : ids) ex.submit(() -> {
                try {
                    var r = c.send(HttpRequest.newBuilder(URI.create(api + "/" + id + "/config?apikey=" + key))
                            .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("[]")).build(), HttpResponse.BodyHandlers.discarding());
                    if (r.statusCode() / 100 == 2) ok.incrementAndGet();
                } catch (Exception ignored) {}
            });
        }
        System.err.println("Added " + ok.get() + "/" + ids.size() + " public indexers to Jackett.");
        return new int[] {ok.get(), ids.size()};
    }

    /**
     * Adds the public indexers to a Jackett we did not start (e.g. the docker container), in the background. Jackett may
     * still be starting, so it retries every 10 s for up to 5 minutes. Safe to run on every start: only missing ones are added.
     */
    public static void autoAddPublicIndexers(Info info) {
        Thread.ofVirtual().start(() -> {
            for (int attempt = 1; attempt <= 30; attempt++) {
                try {
                    addPublicIndexers(info.baseUrl(), info.apiKey());
                    return;
                } catch (Exception e) {
                    System.err.println("Could not add Jackett public indexers (attempt " + attempt + "): " + e.getMessage());
                    try { Thread.sleep(10_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                }
            }
        });
    }

    private static String get(HttpClient c, String url) throws IOException, InterruptedException {
        String body = c.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
        if (body == null || !body.stripLeading().startsWith("[")) throw new IOException("Jackett did not return JSON (not authorised?)");
        return body;
    }

    public void stop() {
        Process p = owned;
        if (p == null) return;
        p.destroy();
        try { if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly(); }
        catch (InterruptedException e) { p.destroyForcibly(); Thread.currentThread().interrupt(); }
    }

    private boolean ping() {
        try {
            HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(2)).build();
            c.send(HttpRequest.newBuilder(URI.create(base + "/")).timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            return true; // any HTTP response means it is up
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
