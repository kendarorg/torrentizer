package com.torrentizer.search;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * One log file per search, in the working directory: {@code yyyyMMdd-HHmmss.<uuid>.log}. First line is the search string;
 * every following line starts with the milliseconds elapsed since the search began.
 */
public final class SearchLog implements AutoCloseable {
    /** The log of the search currently running (engines write their HTTP calls to it); null when none. */
    public static volatile SearchLog current;

    private final BufferedWriter out;
    private final Path file;
    private final long t0 = System.nanoTime();

    private SearchLog(Path file, String query) throws IOException {
        this.file = file;
        out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        out.write(query);
        out.newLine();
        out.flush();
    }

    /** Opens a new log; returns null (logging silently off) if the file cannot be created. */
    public static SearchLog open(String query) {
        try {
            String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "." + UUID.randomUUID() + ".log";
            Path dir = Path.of(System.getProperty("torrentizer.logdir", "")).toAbsolutePath(); // default: working directory
            Files.createDirectories(dir);
            SearchLog l = new SearchLog(dir.resolve(name), query);
            current = l;
            return l;
        } catch (IOException e) {
            return null;
        }
    }

    public Path file() { return file; }

    public long elapsedMs() { return (System.nanoTime() - t0) / 1_000_000; }

    public synchronized void log(String line) {
        try {
            out.write(String.format("%7d ms  %s", elapsedMs(), line.replaceAll("\\s+", " ").trim()));
            out.newLine();
            out.flush();
        } catch (IOException ignored) {}
    }

    /** Null-safe helper for callers that may run without a log. */
    public static void note(String line) {
        SearchLog l = current;
        if (l != null) l.log(line);
    }

    /** Hides secrets in URLs. */
    public static String clean(String url) {
        return url == null ? null : url.replaceAll("(?i)(apikey=)[^&]*", "$1***");
    }

    @Override
    public synchronized void close() {
        try { out.close(); } catch (IOException ignored) {}
        if (current == this) current = null;
    }
}
