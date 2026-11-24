package com.torrentizer.jackett;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Downloads and unpacks a portable Jackett release from GitHub. */
public class JackettInstaller {
    private static final String LATEST = "https://api.github.com/repos/Jackett/Jackett/releases/latest";

    /** Release asset name for this OS/arch, e.g. Jackett.Binaries.LinuxAMDx64.tar.gz */
    public static String assetName(String os, String arch) {
        os = os.toLowerCase();
        boolean arm = arch.toLowerCase().contains("aarch64") || arch.toLowerCase().contains("arm");
        if (os.contains("win")) return "Jackett.Binaries.Windows.zip";
        if (os.contains("mac")) return arm ? "Jackett.Binaries.macOSARM64.tar.gz" : "Jackett.Binaries.macOS.tar.gz";
        return arm ? "Jackett.Binaries.LinuxARM64.tar.gz" : "Jackett.Binaries.LinuxAMDx64.tar.gz";
    }

    public static String binaryName(String os) {
        return os.toLowerCase().contains("win") ? "JackettConsole.exe" : "jackett";
    }

    /** Finds the Jackett executable anywhere under binDir, or null. */
    public static Path findBinary(Path binDir, String os) throws IOException {
        if (!Files.isDirectory(binDir)) return null;
        String name = binaryName(os);
        try (Stream<Path> s = Files.walk(binDir)) {
            return s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals(name)).findFirst().orElse(null);
        }
    }

    /** Downloads the latest release for this platform and extracts it into binDir. */
    public static void install(Path binDir) throws IOException, InterruptedException {
        String os = System.getProperty("os.name"), arch = System.getProperty("os.arch");
        String asset = assetName(os, arch);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpResponse<String> rel = http.send(HttpRequest.newBuilder(URI.create(LATEST))
                .header("User-Agent", "torrentizer").GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (rel.statusCode() != 200) throw new IOException("GitHub API returned HTTP " + rel.statusCode());
        String url = null;
        for (JsonNode a : new ObjectMapper().readTree(rel.body()).path("assets")) {
            if (a.path("name").asText().equals(asset)) url = a.path("browser_download_url").asText();
        }
        if (url == null) throw new IOException("No release asset named " + asset);

        Files.createDirectories(binDir);
        Path archive = Files.createTempFile("jackett", asset.endsWith(".zip") ? ".zip" : ".tar.gz");
        try {
            HttpResponse<Path> dl = http.send(HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "torrentizer").GET().build(),
                    HttpResponse.BodyHandlers.ofFile(archive));
            if (dl.statusCode() != 200) throw new IOException("Download failed: HTTP " + dl.statusCode());
            try (InputStream in = Files.newInputStream(archive)) {
                if (asset.endsWith(".zip")) unzip(in, binDir);
                else untarGz(in, binDir);
            }
        } finally {
            Files.deleteIfExists(archive);
        }
        Path bin = findBinary(binDir, os);
        if (bin == null) throw new IOException("Jackett binary not found after extraction");
        postExtract(binDir, bin, os);
    }

    /** OS-specific finishing: Windows needs nothing, Unix needs the exec bit, macOS also needs the quarantine flag cleared. */
    static void postExtract(Path binDir, Path bin, String os) throws IOException, InterruptedException {
        String o = os.toLowerCase();
        if (o.contains("win")) return;
        makeExecutable(bin);
        if (o.contains("mac")) {
            // Gatekeeper blocks downloaded binaries carrying com.apple.quarantine; also unblock bundled native libs.
            try (Stream<Path> s = Files.walk(binDir)) {
                s.filter(p -> Files.isRegularFile(p) && (p.toString().endsWith(".dylib") || p.equals(bin))).forEach(p -> {
                    try { makeExecutable(p); } catch (IOException ignored) { }
                });
            }
            new ProcessBuilder("xattr", "-dr", "com.apple.quarantine", binDir.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
        }
    }

    /** Resolves an archive entry name inside dir; rejects anything that escapes it. */
    static Path safeResolve(Path dir, String entry) throws IOException {
        Path target = dir.resolve(entry).normalize();
        if (!target.startsWith(dir.normalize())) throw new IOException("Archive entry escapes target dir: " + entry);
        return target;
    }

    public static void unzip(InputStream in, Path dir) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                Path t = safeResolve(dir, e.getName());
                if (e.isDirectory()) { Files.createDirectories(t); continue; }
                Files.createDirectories(t.getParent());
                Files.copy(zin, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Minimal tar.gz reader: regular files, directories, ustar prefix and GNU long names. */
    public static void untarGz(InputStream in, Path dir) throws IOException {
        DataInputStream tar = new DataInputStream(new BufferedInputStream(new GZIPInputStream(in)));
        byte[] h = new byte[512];
        String longName = null;
        while (true) {
            try { tar.readFully(h); } catch (EOFException e) { return; }
            if (h[0] == 0) return; // end-of-archive block
            String name = str(h, 0, 100);
            long size = Long.parseLong(str(h, 124, 12).trim().isEmpty() ? "0" : str(h, 124, 12).trim(), 8);
            char type = (char) h[156];
            String prefix = str(h, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            if (longName != null) { name = longName; longName = null; }
            long padded = (size + 511) / 512 * 512;
            if (type == 'L') { // GNU long name: content is the next entry's name
                byte[] b = new byte[(int) size];
                tar.readFully(b);
                tar.skipNBytes(padded - size);
                longName = new String(b, StandardCharsets.UTF_8).replace("\0", "");
                continue;
            }
            if (type == '5' || name.endsWith("/")) {
                Files.createDirectories(safeResolve(dir, name));
                tar.skipNBytes(padded);
            } else if (type == '0' || type == '\0') {
                Path t = safeResolve(dir, name);
                Files.createDirectories(t.getParent());
                try (OutputStream out = Files.newOutputStream(t)) {
                    long left = size;
                    byte[] buf = new byte[8192];
                    while (left > 0) {
                        int n = tar.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) throw new EOFException("Truncated tar entry " + name);
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                tar.skipNBytes(padded - size);
                String mode = str(h, 100, 8).trim();
                if (!mode.isEmpty() && (Integer.parseInt(mode, 8) & 0100) != 0) makeExecutable(t);
            } else {
                tar.skipNBytes(padded); // symlinks, pax headers, etc.
            }
        }
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    static void makeExecutable(Path p) throws IOException {
        try {
            Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(p));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(p, perms);
        } catch (UnsupportedOperationException ignored) {
            // Windows: nothing to do
        }
    }
}
