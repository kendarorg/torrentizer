package com.torrentizer.ytdlp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/** Runs yt-dlp downloads (at most {@code maxParallel} at a time), tracks their progress and publishes changes as "ytdlp" events. */
public class YtDlpDownloads implements AutoCloseable {
    public enum State { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    public static final class Job {
        public final String id;
        public final String url, format;
        public volatile String title;
        public volatile State state = State.QUEUED;
        public volatile double percent;
        public volatile long speedBps = 0, etaSec = -1;
        public volatile String file, error, name, log;
        public final long createdAt;
        volatile Process process;
        volatile java.io.Closeable stream;
        /** True for a plain http(s)/ftp file fetched by this class instead of yt-dlp. */
        public volatile boolean direct;
        volatile boolean cancelRequested;
        final java.util.concurrent.atomic.AtomicBoolean claim = new java.util.concurrent.atomic.AtomicBoolean();

        public Job(String url, String title) { this(url, title, null); }

        public Job(String url, String title, String format) { this(UUID.randomUUID().toString(), System.currentTimeMillis(), url, title, format); }

        public Job(String id, long createdAt, String url, String title, String format) {
            this.id = id; this.createdAt = createdAt;
            this.format = format == null || format.isBlank() ? null : format.trim();
            this.url = url; this.title = title == null || title.isBlank() ? url : title; }

        public Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id); m.put("url", url); m.put("title", title); m.put("state", state.name());
            m.put("percent", Math.round(percent * 10) / 10.0); m.put("speedBps", speedBps);
            m.put("etaSec", etaSec < 0 ? null : etaSec); m.put("file", file); m.put("error", error); m.put("log", log); m.put("createdAt", createdAt);
            return m;
        }
    }

    /** Where the list of downloads is kept between runs. */
    public interface Persist {
        void save(String id, long createdAt, String json);
        void delete(String id);
        List<String> load();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private volatile Persist persist;
    private volatile boolean closing;

    private final YtDlp ytdlp;
    private final java.util.function.Supplier<Path> outDirSupplier;
    private final Path tempDir;
    private final BiConsumer<String, Object> events;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService pool;

    public YtDlpDownloads(YtDlp ytdlp, java.util.function.Supplier<Path> outDir, Path tempDir, int maxParallel, BiConsumer<String, Object> events) {
        this.ytdlp = ytdlp;
        this.outDirSupplier = outDir;
        this.tempDir = tempDir;
        this.events = events;
        this.pool = Executors.newFixedThreadPool(maxParallel, r -> { Thread t = new Thread(r, "ytdlp-download"); t.setDaemon(true); return t; });
    }

    /** Kills every yt-dlp process left on this machine (e.g. by a previous run), with its children. Returns how many were killed. */
    public static int killStrays() {
        long self = ProcessHandle.current().pid();
        int[] n = {0};
        ProcessHandle.allProcesses().filter(h -> h.pid() != self).filter(h -> h.info().command()
                .map(c -> Path.of(c).getFileName().toString().toLowerCase(java.util.Locale.ROOT).startsWith("yt-dlp")).orElse(false))
                .forEach(h -> {
                    try { h.descendants().forEach(ProcessHandle::destroyForcibly); h.destroyForcibly(); n[0]++; }
                    catch (RuntimeException ignored) { /* already gone or not permitted */ }
                });
        return n[0];
    }

    /**
     * Keeps the list in {@code p} from now on and restores what it holds: finished, failed and cancelled downloads stay as they were,
     * ones that were queued or running when the server stopped start again (a plain file continues from its .part file).
     */
    public void restore(Persist p) {
        this.persist = p;
        List<Job> restart = new ArrayList<>();
        for (String json : p.load()) {
            try {
                com.fasterxml.jackson.databind.JsonNode n = JSON.readTree(json);
                Job j = new Job(n.path("id").asText(), n.path("createdAt").asLong(System.currentTimeMillis()), n.path("url").asText(),
                        n.path("title").asText(null), n.path("format").asText(null));
                j.name = n.path("name").asText(null);
                j.direct = n.path("direct").asBoolean(false);
                j.file = n.path("file").asText(null); j.error = n.path("error").asText(null); j.log = n.path("log").asText(null);
                State st = State.valueOf(n.path("state").asText("FAILED"));
                if (st == State.QUEUED || st == State.RUNNING) { st = State.QUEUED; restart.add(j); }
                else if (st == State.DONE) j.percent = 100;
                j.state = st;
                jobs.put(j.id, j);
            } catch (RuntimeException | java.io.IOException e) { System.err.println("could not restore a video download: " + e.getMessage()); }
        }
        restart.sort(Comparator.comparingLong(j -> j.createdAt));
        for (Job j : restart) pool.execute(() -> run(j));
    }

    private void persist(Job j) {
        Persist p = persist;
        if (p == null || closing || !jobs.containsKey(j.id)) return;
        try {
            var n = JSON.createObjectNode();
            n.put("id", j.id); n.put("createdAt", j.createdAt); n.put("url", j.url); n.put("title", j.title); n.put("format", j.format);
            n.put("name", j.name); n.put("direct", j.direct); n.put("state", j.state.name()); n.put("file", j.file); n.put("error", j.error); n.put("log", j.log);
            p.save(j.id, j.createdAt, JSON.writeValueAsString(n));
        } catch (Exception e) { System.err.println("could not save a video download: " + e.getMessage()); }
    }

    private void forget(String id) {
        Persist p = persist;
        if (p != null) try { p.delete(id); } catch (RuntimeException e) { System.err.println("could not forget a video download: " + e.getMessage()); }
    }

    public Path tempDir() { return tempDir; }

    /** Partial files of failed or cancelled plain-file downloads: Restart continues from them, so they are not leftovers. */
    public java.util.Set<Path> resumableFiles() {
        java.util.Set<Path> out = new java.util.HashSet<>();
        for (Job j : jobs.values()) if (j.direct && j.state != State.DONE) {
            out.add(partOf(j).toAbsolutePath().normalize());
            out.add(tempDir.resolve(j.id + ".part.etag").toAbsolutePath().normalize());
        }
        return out;
    }

    /** True while a download is queued or running. */
    public boolean hasActive() { return jobs.values().stream().anyMatch(j -> j.state == State.QUEUED || j.state == State.RUNNING); }

    public Path outDir() { return outDirSupplier.get(); }

    public Job add(String url, String title) { return add(url, title, null); }

    /** format is a yt-dlp format selector (e.g. "137+bestaudio" or "bestaudio"); null/blank means yt-dlp's default best. */
    public Job add(String url, String title, String format) { return add(url, title, format, null); }

    /** name, when not blank, replaces the file name without its extension (illegal characters are removed). */
    public Job add(String url, String title, String format, String name) {
        if (url == null || !url.matches("(?i)https?://.+")) throw new IllegalArgumentException("an http(s) URL is required");
        Job j = new Job(url, title, format);
        String n = name == null ? "" : name.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "").trim();
        j.name = n.isEmpty() || n.equals(".") || n.equals("..") ? null : n;
        if (j.name != null) j.title = j.name;
        jobs.put(j.id, j);
        persist(j);
        publish(j);
        pool.execute(() -> run(j));
        return j;
    }

    /** A plain file link (http, https or ftp), downloaded as it is; name, when not blank, replaces the file name without its extension. */
    public Job addDirect(String url, String name) {
        if (url == null || !url.matches("(?i)(https?|ftp)://.+")) throw new IllegalArgumentException("an http, https or ftp URL is required");
        Job j = new Job(url, null, null);
        j.direct = true;
        String n = name == null ? "" : name.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "").trim();
        j.name = n.isEmpty() || n.equals(".") || n.equals("..") ? null : n;
        if (j.name != null) j.title = j.name;
        jobs.put(j.id, j);
        persist(j);
        publish(j);
        pool.execute(() -> run(j));
        return j;
    }

    public List<Map<String, Object>> list() {
        return jobs.values().stream().sorted(Comparator.comparingLong((Job j) -> j.createdAt).reversed()).map(Job::view).toList();
    }

    /** Renames the file of a finished download on disk and in the list. */
    public Job rename(String id, String newName) {
        Job j = jobs.get(id);
        if (j == null) throw new NoSuchElementException("no such download");
        if (j.state != State.DONE || j.file == null) throw new IllegalStateException("download is not finished");
        String name = newName == null ? "" : newName.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) throw new IllegalArgumentException("name has no usable characters");
        Path from = Path.of(j.file), to = from.resolveSibling(name);
        try {
            if (!to.equals(from)) {
                if (Files.exists(to)) throw new IllegalStateException("a file named " + name + " already exists");
                Files.move(from, to);
            }
        } catch (java.io.IOException e) { throw new IllegalStateException("could not rename: " + e.getMessage()); }
        j.file = to.toString();
        persist(j);
        publish(j);
        return j;
    }

    public void cancel(String id) {
        Job j = jobs.get(id);
        if (j == null) throw new NoSuchElementException("no such download");
        j.cancelRequested = true;
        kill(j.process);
        closeQuietly(j.stream);
        if (j.state == State.QUEUED || j.state == State.RUNNING) { j.state = State.CANCELLED; j.speedBps = 0; j.etaSec = -1; persist(j); publish(j); }
    }

    /** Starts a failed or cancelled download again. A plain file continues from the .part file it left; yt-dlp continues its own partial files. */
    public Job retry(String id) {
        Job j = jobs.get(id);
        if (j == null) throw new NoSuchElementException("no such download");
        if (j.state != State.FAILED && j.state != State.CANCELLED) throw new IllegalStateException("only a failed or cancelled download can be restarted");
        if (j.claim.get()) throw new IllegalStateException("the download is still stopping; try again in a moment");
        j.cancelRequested = false;
        j.error = null; j.log = null; j.speedBps = 0; j.etaSec = -1;
        j.state = State.QUEUED;
        persist(j);
        publish(j);
        pool.execute(() -> run(j));
        return j;
    }

    /** Stops yt-dlp together with its children (ffmpeg, or the real process behind a launcher), which would otherwise keep the pipe open. */
    private static void kill(Process p) {
        if (p == null) return;
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /** Deletes jobs from the list; queued and running ones are cancelled first. With deleteData the downloaded file is deleted too. Returns id -> reason for the ones that failed. */
    public Map<String, String> delete(Collection<String> ids, boolean deleteData) {
        Map<String, String> failed = new LinkedHashMap<>();
        for (String id : ids) {
            Job j = jobs.get(id);
            if (j == null) { failed.put(id, "no such download"); continue; }
            cancel(id);
            jobs.remove(id);
            forget(id);
            dropPart(j);
            if (deleteData && j.file != null) {
                try { Files.deleteIfExists(Path.of(j.file)); } catch (IOException | RuntimeException e) { failed.put(id, "could not delete " + j.file + ": " + e.getMessage()); }
            }
        }
        return failed;
    }

    /** Removes finished, failed and cancelled jobs from the list (files stay on disk). */
    public int clearFinished() {
        int n = 0;
        for (Job j : List.copyOf(jobs.values())) {
            if (j.state == State.DONE || j.state == State.FAILED || j.state == State.CANCELLED) { jobs.remove(j.id); forget(j.id); dropPart(j); n++; }
        }
        return n;
    }

    private void publish(Job j) { if (!jobs.containsKey(j.id)) return; events.accept("ytdlp", j.view()); }

    private void run(Job j) {
        if (j.state != State.QUEUED && j.state != State.RUNNING) return; // cancelled while queued, or an older duplicate task
        if (!j.claim.compareAndSet(false, true)) return;
        try { run0(j); } finally { j.claim.set(false); }
    }

    private void run0(Job j) {
        if (j.cancelRequested) { j.state = State.CANCELLED; publish(j); return; }
        j.state = State.RUNNING;
        publish(j);
        try {
            Files.createDirectories(outDir());
            Files.createDirectories(tempDir);
            if (j.direct) { runDirect(j); return; }
            Process p = new ProcessBuilder(command(j)).redirectErrorStream(true).start();
            j.process = p;
            if (j.cancelRequested) kill(p);
            java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
            long lastPublish = 0;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("TZTITLE:")) { String t = line.substring(8).trim(); if (!t.isEmpty() && t.equals(j.url)) { /* keep */ } else if (!t.isEmpty() && j.title.equals(j.url)) { j.title = t; persist(j); publish(j); } continue; }
                    if (line.startsWith("TZFILE:")) { j.file = line.substring(7).trim(); continue; }
                    if (line.startsWith("TZPROG ")) {
                        parseProgress(j, line);
                        long now = System.currentTimeMillis();
                        if (now - lastPublish > 500) { publish(j); lastPublish = now; }
                        continue;
                    }
                    if (tail.size() >= 60) tail.removeFirst();
                    tail.add(line.length() > 500 ? line.substring(0, 500) + "…" : line);
                }
            }
            int code = p.waitFor();
            if (j.cancelRequested) j.state = State.CANCELLED;
            else if (code == 0) { enforceName(j); j.state = State.DONE; j.percent = 100; j.speedBps = 0; j.etaSec = -1; }
            else {
                j.state = State.FAILED;
                j.error = tail.stream().filter(l -> l.startsWith("ERROR")).reduce((a, b) -> b).orElse("yt-dlp exited with code " + code);
                j.log = String.join("\n", tail);
                System.err.println("yt-dlp failed (exit " + code + ") for " + j.url + ":\n" + j.log);
            }
        } catch (IOException e) {
            j.state = State.FAILED; j.error = String.valueOf(e.getMessage());
        } catch (InterruptedException e) {
            j.state = State.CANCELLED; Thread.currentThread().interrupt();
        } finally {
            persist(j);
            publish(j);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) { /* already closed */ }
    }

    private static final int DIRECT_ATTEMPTS = 5;
    private static final long[] BACKOFF_MS = {2_000, 5_000, 10_000, 20_000};
    private static final long STALL_MS = 60_000;

    private record Meta(String disposition, String path) {}

    /** An error that retrying will not fix. */
    private static final class Fatal extends IOException { Fatal(String m) { super(m); } }

    private Path partOf(Job j) { return tempDir.resolve(j.id + ".part"); }

    private void dropPart(Job j) {
        if (!j.direct) return;
        try { Files.deleteIfExists(partOf(j)); Files.deleteIfExists(tempDir.resolve(j.id + ".part.etag")); } catch (IOException ignored) { /* best effort */ }
    }

    /**
     * Downloads the link as a plain file into a temporary .part file, then moves it to the output folder. A failed or stalled transfer
     * is retried a few times, each time continuing from what the .part file holds; the file is kept when it finally fails, so Restart continues too.
     */
    private void runDirect(Job j) throws IOException, InterruptedException {
        Path part = partOf(j);
        Meta meta = null;
        IOException last = null;
        for (int attempt = 1; attempt <= DIRECT_ATTEMPTS && !j.cancelRequested; attempt++) {
            try { meta = fetchInto(j, part); last = null; break; }
            catch (IOException e) {
                if (j.cancelRequested) break;
                last = e;
                if (e instanceof Fatal || e instanceof Ftp.Fatal || attempt == DIRECT_ATTEMPTS) break;
                j.speedBps = 0; j.etaSec = -1;
                j.log = "Attempt " + attempt + " of " + DIRECT_ATTEMPTS + " failed (" + e.getMessage() + "); continuing from "
                        + (Files.exists(part) ? Files.size(part) : 0) + " bytes";
                publish(j);
                long wait = BACKOFF_MS[Math.min(attempt - 1, BACKOFF_MS.length - 1)];
                for (long w = 0; w < wait && !j.cancelRequested; w += 250) Thread.sleep(250);
            }
        }
        if (j.cancelRequested) { j.state = State.CANCELLED; j.speedBps = 0; j.etaSec = -1; return; }
        if (last != null) throw last;
        String fn = fileName(meta.disposition(), meta.path());
        int dot = fn.lastIndexOf('.');
        String ext = dot > 0 ? fn.substring(dot) : "";
        String base = j.name != null ? j.name : dot > 0 ? fn.substring(0, dot) : fn;
        Path to = outDir().resolve(base + ext);
        for (int i = 2; Files.exists(to); i++) to = outDir().resolve(base + " (" + i + ")" + ext);
        Files.move(part, to);
        Files.deleteIfExists(tempDir.resolve(j.id + ".part.etag"));
        j.file = to.toString();
        j.log = null; j.error = null;
        if (j.title.equals(j.url) || j.name == null) j.title = to.getFileName().toString();
        j.state = State.DONE; j.percent = 100; j.speedBps = 0; j.etaSec = -1;
    }

    /** One transfer attempt: appends to the .part file from where it stands, or starts over when the server can't resume. */
    private Meta fetchInto(Job j, Path part) throws IOException {
        long offset = Files.exists(part) ? Files.size(part) : 0;
        java.io.InputStream in;
        long total;
        String disposition = null, finalPath;
        Path etagFile = tempDir.resolve(j.id + ".part.etag");
        if (j.url.regionMatches(true, 0, "ftp", 0, 3)) {
            java.net.URI uri = java.net.URI.create(j.url);
            finalPath = uri.getPath();
            if (finalPath == null || finalPath.isEmpty()) throw new Fatal("the FTP link has no file path");
            Ftp ftp = Ftp.open(uri);
            try {
                total = ftp.size(finalPath);
                if (total >= 0 && offset == total && offset > 0) { ftp.close(); j.percent = 100; return new Meta(null, finalPath); }
                if (total >= 0 && offset > total) offset = 0;
                in = ftp.retrieve(finalPath, offset);
                if (offset > 0 && !ftp.resumed) offset = 0;
            } catch (IOException | RuntimeException e) { ftp.close(); throw e; }
        } else {
            var client = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                    .connectTimeout(java.time.Duration.ofSeconds(30)).build();
            var rb = java.net.http.HttpRequest.newBuilder(java.net.URI.create(j.url)).header("User-Agent", "Mozilla/5.0")
                    .timeout(java.time.Duration.ofSeconds(60)).GET();
            if (offset > 0) {
                rb.header("Range", "bytes=" + offset + "-");
                try { if (Files.exists(etagFile)) rb.header("If-Range", Files.readString(etagFile).trim()); } catch (IOException ignored) { /* no validator */ }
            }
            java.net.http.HttpResponse<java.io.InputStream> resp;
            try { resp = client.send(rb.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream()); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
            int sc = resp.statusCode();
            var h = resp.headers();
            finalPath = resp.uri().getPath();
            disposition = h.firstValue("Content-Disposition").orElse(null);
            if (sc == 416 && offset > 0) {
                resp.body().close();
                String cr = h.firstValue("Content-Range").orElse("");
                if (cr.matches("(?i)bytes \\*/" + offset)) { j.percent = 100; return new Meta(disposition, finalPath); }
                Files.deleteIfExists(part);
                throw new IOException("the file changed on the server; starting again");
            }
            if (sc / 100 != 2) {
                resp.body().close();
                String m = "HTTP " + sc;
                if (sc >= 400 && sc < 500 && sc != 408 && sc != 429) throw new Fatal(m);
                throw new IOException(m);
            }
            if (sc == 206) {
                String cr = h.firstValue("Content-Range").orElse("");
                var m = java.util.regex.Pattern.compile("(?i)bytes (\\d+)-\\d+/(\\d+|\\*)").matcher(cr);
                if (!m.find() || Long.parseLong(m.group(1)) != offset) { resp.body().close(); Files.deleteIfExists(part); throw new IOException("unexpected range in the reply; starting again"); }
                total = m.group(2).equals("*") ? -1 : Long.parseLong(m.group(2));
            } else {
                offset = 0;
                total = h.firstValueAsLong("Content-Length").orElse(-1);
            }
            String validator = h.firstValue("ETag").filter(e -> !e.startsWith("W/")).orElse(h.firstValue("Last-Modified").orElse(null));
            if (validator != null) { try { Files.writeString(etagFile, validator); } catch (IOException ignored) { /* resume without validator */ } }
            else Files.deleteIfExists(etagFile);
            in = resp.body();
        }
        j.stream = in;
        long[] lastRead = {System.currentTimeMillis()};
        boolean[] finished = {false};
        java.io.InputStream src = in;
        Thread watchdog = Thread.startVirtualThread(() -> { // a stalled connection has no read timeout of its own
            try {
                while (!finished[0]) {
                    Thread.sleep(2_000);
                    if (System.currentTimeMillis() - lastRead[0] > STALL_MS) { closeQuietly(src); return; }
                }
            } catch (InterruptedException ignored) { /* done */ }
        });
        long done = offset, lastBytes = done, lastAt = System.currentTimeMillis();
        try (in; java.io.OutputStream out = offset > 0
                ? Files.newOutputStream(part, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND)
                : Files.newOutputStream(part, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while (!j.cancelRequested && (n = in.read(buf)) > 0) {
                lastRead[0] = System.currentTimeMillis();
                out.write(buf, 0, n);
                done += n;
                long now = lastRead[0];
                if (now - lastAt >= 500) {
                    j.speedBps = (done - lastBytes) * 1000 / (now - lastAt);
                    if (total > 0) { j.percent = 100.0 * done / total; j.etaSec = j.speedBps > 0 ? (total - done) / j.speedBps : -1; }
                    lastBytes = done; lastAt = now;
                    publish(j);
                }
            }
        } catch (IOException e) {
            if (!j.cancelRequested) throw new IOException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
        } finally {
            finished[0] = true;
            watchdog.interrupt();
            j.stream = null;
        }
        if (!j.cancelRequested && total > 0 && done != total) throw new IOException("connection closed at " + done + " of " + total + " bytes");
        return new Meta(disposition, finalPath);
    }

    /** The file name from Content-Disposition, else the last segment of the URL path, else "download"; illegal characters removed. */
    static String fileName(String disposition, String path) {
        String n = null;
        if (disposition != null) {
            var m = java.util.regex.Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(disposition);
            if (m.find()) n = java.net.URLDecoder.decode(m.group(1).trim(), StandardCharsets.UTF_8);
        }
        if (n == null && path != null) {
            String seg = path.substring(path.lastIndexOf('/') + 1);
            if (!seg.isEmpty()) n = java.net.URLDecoder.decode(seg.replace("+", "%2B"), StandardCharsets.UTF_8);
        }
        if (n != null) n = n.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "").trim();
        return n == null || n.isEmpty() || n.equals(".") || n.equals("..") ? "download" : n;
    }

    /** yt-dlp may add format ids or other decorations (e.g. "name.f137.mp4"); a name the user set must stay exactly as typed. */
    private static void enforceName(Job j) {
        if (j.name == null || j.file == null) return;
        try {
            Path from = Path.of(j.file);
            String fn = from.getFileName().toString();
            int dot = fn.lastIndexOf('.');
            String ext = dot > 0 ? fn.substring(dot) : "";
            if (fn.equals(j.name + ext)) return;
            Path to = from.resolveSibling(j.name + ext);
            if (Files.exists(to)) return;
            Files.move(from, to);
            j.file = to.toString();
        } catch (IOException | RuntimeException e) { System.err.println("could not apply the chosen name: " + e.getMessage()); }
    }

    List<String> command(Job j) throws IOException, InterruptedException {
        List<String> c = new ArrayList<>(List.of(ytdlp.ensure()));
        try { ytdlp.ffmpeg().ensure(); } catch (IOException e) { System.err.println("ffmpeg unavailable, merging formats may fail: " + e.getMessage()); }
        if (ytdlp.ffmpeg().location() != null) { c.add("--ffmpeg-location"); c.add(ytdlp.ffmpeg().location()); }
        if (j.format != null) { c.add("-f"); c.add(j.format); }
        c.addAll(List.of("--merge-output-format", "mkv", "--no-playlist", "--newline", "--progress", "--no-simulate", "--no-colors",
                "-P", "home:" + outDir(), "-P", "temp:" + tempDir,
                "-o", j.name != null ? j.name.replace("%", "%%") + ".%(ext)s" : "%(title).150B [%(id)s].%(ext)s",
                "--progress-template", "download:TZPROG %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s %(progress.speed)s %(progress.eta)s",
                "--print", "before_dl:TZTITLE:%(title)s", "--print", "after_move:TZFILE:%(filepath)s", "--", j.url));
        return c;
    }

    /** "TZPROG downloaded total estimate speed eta", each possibly "NA". */
    static void parseProgress(Job j, String line) {
        String[] f = line.split("\\s+");
        if (f.length < 6) return;
        double done = num(f[1]), total = num(f[2]);
        if (Double.isNaN(total) || total <= 0) total = num(f[3]);
        if (!Double.isNaN(done) && !Double.isNaN(total) && total > 0) j.percent = Math.min(100, 100 * done / total);
        double speed = num(f[4]), eta = num(f[5]);
        j.speedBps = Double.isNaN(speed) ? 0 : (long) speed;
        j.etaSec = Double.isNaN(eta) ? -1 : (long) eta;
    }

    private static double num(String s) {
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return Double.NaN; }
    }

    @Override
    public void close() {
        closing = true; // downloads interrupted by shutdown stay queued/running in the saved list and restart next time
        for (Job j : jobs.values()) { j.cancelRequested = true; Process p = j.process; kill(p); }
        pool.shutdownNow();
    }
}
