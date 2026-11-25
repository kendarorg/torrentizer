package com.torrentizer.ytdlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Locates, installs and runs yt-dlp. Lookup order: the portable copy in the data dir (installed or updated from the UI),
 * then YTDLP_PATH, then "yt-dlp" on the PATH (the Docker image ships one in /usr/local/bin). If none exists it is installed portably.
 */
public class YtDlp {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/";

    private final Path portableDir;
    private final String configuredPath;
    private final String baseUrl;
    private final Ffmpeg ffmpeg;
    private volatile boolean installing;
    private volatile String lastError;

    public YtDlp(Path dataDir, String configuredPath) { this(dataDir, configuredPath, BASE); }

    YtDlp(Path dataDir, String configuredPath, String baseUrl) {
        this.portableDir = dataDir.resolve("yt-dlp");
        this.ffmpeg = new Ffmpeg(dataDir);
        this.configuredPath = configuredPath == null || configuredPath.isBlank() ? null : configuredPath;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
    }

    /** Release asset for this OS/arch (standalone builds, no Python needed). */
    public static String assetName(String os, String arch) {
        os = os.toLowerCase();
        arch = arch.toLowerCase();
        boolean arm = arch.contains("aarch64") || arch.contains("arm");
        if (os.contains("win")) return "yt-dlp.exe";
        if (os.contains("mac")) return "yt-dlp_macos";
        return arm ? "yt-dlp_linux_aarch64" : "yt-dlp_linux";
    }

    static boolean windows() { return System.getProperty("os.name").toLowerCase().contains("win"); }

    Path portableBinary() { return portableDir.resolve(windows() ? "yt-dlp.exe" : "yt-dlp"); }

    /** The command to run, or null when yt-dlp is not available. */
    public synchronized String command() {
        Path p = portableBinary();
        if (Files.isRegularFile(p)) return p.toString();
        if (configuredPath != null && Files.isRegularFile(Path.of(configuredPath))) return configuredPath;
        return version("yt-dlp") != null ? "yt-dlp" : null;
    }

    public Ffmpeg ffmpeg() { return ffmpeg; }

    public record Status(boolean installed, String version, String path, String source, boolean installing, String error,
                         boolean ffmpegInstalled, String ffmpegVersion) {}

    public Status status() {
        String cmd = command();
        String source = cmd == null ? null : cmd.equals(portableBinary().toString()) ? "portable" : "system";
        boolean ff = ffmpeg.available();
        return new Status(cmd != null, cmd == null ? null : version(cmd), cmd, source, installing, lastError, ff, ff ? ffmpeg.version() : null);
    }

    static String version(String cmd) {
        try {
            Process p = new ProcessBuilder(cmd, "--version").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); return null; }
            return p.exitValue() == 0 && !out.isEmpty() ? out.lines().findFirst().orElse(null) : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Returns the command, installing a portable copy first if none is available. */
    public String ensure() throws IOException, InterruptedException {
        String c = command();
        if (c != null) return c;
        install();
        c = command();
        if (c == null) throw new IOException("yt-dlp could not be installed");
        return c;
    }

    /** Downloads the latest release into the data dir, replacing any portable copy. Returns the new version. */
    public String install() throws IOException, InterruptedException {
        synchronized (this) {
            if (installing) throw new IllegalStateException("yt-dlp installation already running");
            installing = true;
        }
        try {
            String asset = assetName(System.getProperty("os.name"), System.getProperty("os.arch"));
            Files.createDirectories(portableDir);
            Path tmp = Files.createTempFile(portableDir, "yt-dlp", ".download");
            try {
                HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
                HttpResponse<Path> r = http.send(HttpRequest.newBuilder(URI.create(baseUrl + asset)).header("User-Agent", "torrentizer").GET().build(),
                        HttpResponse.BodyHandlers.ofFile(tmp));
                if (r.statusCode() != 200) throw new IOException("Download failed: HTTP " + r.statusCode());
                makeExecutable(tmp);
                String v = version(tmp.toString());
                if (v == null) throw new IOException("Downloaded yt-dlp does not run on this system");
                Files.move(tmp, portableBinary(), StandardCopyOption.REPLACE_EXISTING);
                lastError = null;
                ffmpeg.install(); // latest ffmpeg too, so merging formats works
                return v;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | RuntimeException e) {
            lastError = e.getMessage();
            throw e;
        } finally {
            installing = false;
        }
    }

    private static void makeExecutable(Path p) throws IOException {
        try {
            Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(p));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(p, perms);
        } catch (UnsupportedOperationException ignored) { /* Windows */ }
    }

    /** One search hit. */
    public record Entry(String id, String title, String url, String uploader, Long durationSec, Long views, String thumbnail, String extractor) {}

    /** A plain term is searched on YouTube ("ytsearchN:"); an http(s) URL is expanded (playlists/channels give several entries). */
    public List<Entry> search(String query, int limit) throws IOException, InterruptedException {
        return search(query, limit, 0);
    }

    /** As {@link #search(String, int)}, keeping only videos of at least minDurationSec (entries of unknown duration are dropped when it is above 0). */
    public List<Entry> search(String query, int limit, long minDurationSec) throws IOException, InterruptedException {
        String q = query.trim();
        if (q.isEmpty()) throw new IllegalArgumentException("query required");
        int want = Math.max(1, Math.min(limit, 50));
        int n = minDurationSec > 0 ? Math.min(want * 3, 100) : want; // fetch more when filtering, so enough remain
        String target = q.matches("(?i)https?://.+") ? q : "ytsearch" + n + ":" + q;
        Process p = new ProcessBuilder(ensure(), "--flat-playlist", "--dump-single-json", "--no-warnings", "--playlist-end", String.valueOf(n), target)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("yt-dlp search timed out"); }
        if (p.exitValue() != 0) throw new IOException("yt-dlp search failed (exit " + p.exitValue() + ")");
        List<Entry> all = parse(JSON.readTree(out));
        if (minDurationSec <= 0) return all;
        return all.stream().filter(e -> e.durationSec() != null && e.durationSec() >= minDurationSec).limit(want).toList();
    }

    /** One downloadable format of a video. */
    public record Format(String id, String ext, String resolution, Double fps, String vcodec, String acodec, Long sizeBytes, Double bitrateKbps, String note, String kind) {}

    /** The formats yt-dlp offers for one video URL, best first. kind is "video+audio", "video" (needs audio merged in) or "audio". */
    public List<Format> formats(String url) throws IOException, InterruptedException {
        if (url == null || !url.matches("(?i)https?://.+")) throw new IllegalArgumentException("an http(s) URL is required");
        Process p = new ProcessBuilder(ensure(), "--no-playlist", "--dump-single-json", "--no-warnings", url)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("yt-dlp timed out"); }
        if (p.exitValue() != 0) throw new IOException("yt-dlp could not read this link (exit " + p.exitValue() + ")");
        return parseFormats(JSON.readTree(out));
    }

    static List<Format> parseFormats(JsonNode root) {
        List<Format> out = new ArrayList<>();
        for (JsonNode f : root.path("formats")) {
            String id = text(f, "format_id");
            if (id == null || "none".equals(text(f, "protocol")) || id.startsWith("sb")) continue; // storyboards
            String v = text(f, "vcodec") == null ? "none" : text(f, "vcodec"), a = text(f, "acodec") == null ? "none" : text(f, "acodec");
            boolean hasV = !v.equals("none"), hasA = !a.equals("none");
            if (!hasV && !hasA) continue;
            Long size = f.hasNonNull("filesize") ? Long.valueOf(f.get("filesize").asLong()) : f.hasNonNull("filesize_approx") ? Long.valueOf(f.get("filesize_approx").asLong()) : null;
            out.add(new Format(id, text(f, "ext"), hasV ? text(f, "resolution") : "audio only", f.hasNonNull("fps") ? Double.valueOf(f.get("fps").asDouble()) : null,
                    hasV ? v : null, hasA ? a : null, size, f.hasNonNull("abr") ? Double.valueOf(f.get("abr").asDouble()) : f.hasNonNull("tbr") ? Double.valueOf(f.get("tbr").asDouble()) : null,
                    text(f, "format_note"), hasV && hasA ? "video+audio" : hasV ? "video" : "audio"));
        }
        java.util.Collections.reverse(out); // yt-dlp lists worst first
        return out;
    }

    static List<Entry> parse(JsonNode root) {
        List<Entry> out = new ArrayList<>();
        JsonNode entries = root.path("entries");
        if (entries.isArray()) for (JsonNode e : entries) add(out, e);
        else add(out, root);
        return out;
    }

    private static void add(List<Entry> out, JsonNode e) {
        if (e == null || e.isNull() || e.isMissingNode()) return;
        String url = text(e, "webpage_url");
        if (url == null) url = text(e, "url");
        if (url == null) return;
        String thumb = text(e, "thumbnail");
        if (thumb == null && e.path("thumbnails").isArray() && !e.path("thumbnails").isEmpty())
            thumb = text(e.path("thumbnails").get(e.path("thumbnails").size() - 1), "url");
        String uploader = text(e, "uploader");
        if (uploader == null) uploader = text(e, "channel");
        out.add(new Entry(text(e, "id"), text(e, "title") == null ? url : text(e, "title"), url, uploader,
                e.hasNonNull("duration") ? Long.valueOf((long) e.get("duration").asDouble()) : null,
                e.hasNonNull("view_count") ? Long.valueOf(e.get("view_count").asLong()) : null, thumb,
                text(e, "ie_key") != null ? text(e, "ie_key") : text(e, "extractor_key")));
    }

    private static String text(JsonNode n, String f) {
        return n.hasNonNull(f) && !n.get(f).asText().isBlank() ? n.get(f).asText() : null;
    }
}
