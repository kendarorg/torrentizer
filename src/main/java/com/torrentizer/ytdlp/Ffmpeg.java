package com.torrentizer.ytdlp;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Portable ffmpeg (needed by yt-dlp to merge video and audio): a copy in the data dir, else the one on the PATH, else installed on demand. */
public class Ffmpeg {
    private static final String BTBN = "https://github.com/yt-dlp/FFmpeg-Builds/releases/latest/download/";

    private final Path dir;
    private final String baseUrl;
    private volatile boolean installing;

    public Ffmpeg(Path dataDir) { this(dataDir, null); }

    Ffmpeg(Path dataDir, String baseUrlOverride) {
        this.dir = dataDir.resolve("ffmpeg");
        this.baseUrl = baseUrlOverride;
    }

    /** Download URL for this OS/arch: yt-dlp's FFmpeg builds for Windows and Linux, evermeet.cx for macOS. */
    static String url(String os, String arch, String override) {
        os = os.toLowerCase();
        boolean arm = arch.toLowerCase().contains("aarch64") || arch.toLowerCase().contains("arm");
        String base = override == null ? BTBN : override.endsWith("/") ? override : override + "/";
        if (os.contains("win")) return base + "ffmpeg-master-latest-win64-gpl.zip";
        if (os.contains("mac")) return override == null ? "https://evermeet.cx/ffmpeg/getrelease/zip" : base + "ffmpeg-macos.zip";
        return base + (arm ? "ffmpeg-master-latest-linuxarm64-gpl.tar.xz" : "ffmpeg-master-latest-linux64-gpl.tar.xz");
    }

    private Path portable() { return dir.resolve(YtDlp.windows() ? "ffmpeg.exe" : "ffmpeg"); }

    /** Directory to give yt-dlp as --ffmpeg-location, or null when ffmpeg is on the PATH (or missing). */
    public String location() {
        return Files.isRegularFile(portable()) ? dir.toString() : null;
    }

    public boolean available() { return location() != null || runs("ffmpeg"); }

    public String version() {
        String cmd = Files.isRegularFile(portable()) ? portable().toString() : "ffmpeg";
        try {
            Process p = new ProcessBuilder(cmd, "-version").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor(20, TimeUnit.SECONDS);
            String first = out.lines().findFirst().orElse("");
            return first.startsWith("ffmpeg version") ? first.split("\\s+")[2] : null;
        } catch (IOException e) { return null; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
    }

    private static boolean runs(String cmd) {
        try {
            Process p = new ProcessBuilder(cmd, "-version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) { return false; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    public void ensure() throws IOException, InterruptedException {
        if (!available()) install();
    }

    /** Downloads the latest build and extracts ffmpeg (and ffprobe) into the data dir. */
    public synchronized void install() throws IOException, InterruptedException {
        if (installing) throw new IllegalStateException("ffmpeg installation already running");
        installing = true;
        try {
            Files.createDirectories(dir);
            String url = url(System.getProperty("os.name"), System.getProperty("os.arch"), baseUrl);
            Path tmp = Files.createTempFile(dir, "ffmpeg", ".download");
            try {
                HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
                HttpResponse<Path> r = http.send(HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "torrentizer").GET().build(),
                        HttpResponse.BodyHandlers.ofFile(tmp));
                if (r.statusCode() != 200) throw new IOException("ffmpeg download failed: HTTP " + r.statusCode());
                try (InputStream in = new BufferedInputStream(Files.newInputStream(tmp))) {
                    if (url.endsWith(".tar.xz")) extractTarXz(in, dir);
                    else extractZip(in, dir);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            if (!Files.isRegularFile(portable())) throw new IOException("ffmpeg not found in the downloaded archive");
        } finally {
            installing = false;
        }
    }

    private static boolean wanted(String entry) {
        String n = entry.substring(entry.lastIndexOf('/') + 1);
        return n.equals("ffmpeg") || n.equals("ffprobe") || n.equals("ffmpeg.exe") || n.equals("ffprobe.exe");
    }

    static void extractTarXz(InputStream in, Path dir) throws IOException {
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new XZCompressorInputStream(in))) {
            TarArchiveEntry e;
            while ((e = tar.getNextEntry()) != null) {
                if (e.isFile() && wanted(e.getName())) write(tar, dir.resolve(e.getName().substring(e.getName().lastIndexOf('/') + 1)));
            }
        }
    }

    static void extractZip(InputStream in, Path dir) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (!e.isDirectory() && wanted(e.getName())) write(zin, dir.resolve(e.getName().substring(e.getName().lastIndexOf('/') + 1)));
            }
        }
    }

    private static void write(InputStream in, Path target) throws IOException {
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        try {
            Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(target));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(target, perms);
        } catch (UnsupportedOperationException ignored) { /* Windows */ }
    }
}
