package com.torrentizer.cleanup;

import com.torrentizer.group.GroupManager;
import com.torrentizer.ytdlp.YtDlpDownloads;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/** Finds and deletes partial download data nothing is using any more: torrent data folders and yt-dlp temp files. */
public final class Cleanup {
    private final GroupManager groups;
    private final YtDlpDownloads yt;

    public Cleanup(GroupManager groups, YtDlpDownloads yt) { this.groups = groups; this.yt = yt; }

    /** Leftovers on disk, as {path, kind, sizeBytes}, plus whether yt-dlp temp files were skipped because a video download is active. */
    public Map<String, Object> scan() {
        List<Map<String, Object>> items = new ArrayList<>();
        boolean ytBusy = yt != null && yt.hasActive();
        for (Path p : orphans(ytBusy)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", p.toString());
            m.put("kind", yt != null && p.startsWith(yt.tempDir().toAbsolutePath().normalize()) ? "video" : "torrent");
            m.put("sizeBytes", size(p));
            items.add(m);
        }
        return Map.of("items", items, "videoBusy", ytBusy, "totalBytes", items.stream().mapToLong(m -> (Long) m.get("sizeBytes")).sum());
    }

    /** Deletes the given paths, but only those the scan reports; returns path -> reason for the ones that failed. */
    public Map<String, String> delete(Collection<String> paths) {
        Set<Path> allowed = new HashSet<>(orphans(yt != null && yt.hasActive()));
        Map<String, String> failed = new LinkedHashMap<>();
        for (String s : paths) {
            Path p;
            try { p = Path.of(s).toAbsolutePath().normalize(); } catch (RuntimeException e) { failed.put(s, "invalid path"); continue; }
            if (!allowed.contains(p)) { failed.put(s, "not a leftover (anymore)"); continue; }
            try { deleteTree(p); } catch (IOException e) { failed.put(s, e.getMessage()); }
        }
        return failed;
    }

    private List<Path> orphans(boolean ytBusy) {
        List<Path> out = new ArrayList<>();
        Path dl = Path.of(groups.downloadDir()).toAbsolutePath().normalize();
        Path ytTemp = yt == null ? null : yt.tempDir().toAbsolutePath().normalize();
        Set<String> active = new HashSet<>();
        Set<Path> keep = new HashSet<>();
        for (Map<String, Object> m : groups.downloadViews()) {
            active.add(String.valueOf(m.get("hash")).toLowerCase(Locale.ROOT));
            if (m.get("path") != null) keep.add(Path.of((String) m.get("path")).toAbsolutePath().normalize());
        }
        for (Map<String, Object> m : groups.finishedDownloads()) {
            if (m.get("path") != null) keep.add(Path.of((String) m.get("path")).toAbsolutePath().normalize());
        }
        if (Files.isDirectory(dl)) {
            for (Path e : list(dl)) {
                if (e.equals(ytTemp) || inUse(e, keep)) continue;
                if (Files.isDirectory(e) && isHash(e.getFileName().toString()) && active.contains(e.getFileName().toString().toLowerCase(Locale.ROOT))) continue;
                List<Path> kids = Files.isDirectory(e) ? list(e) : List.of();
                if (!kids.isEmpty() && kids.stream().allMatch(k -> Files.isDirectory(k) && isHash(k.getFileName().toString())) && !isHash(e.getFileName().toString())) {
                    // old layout: {group}/{hash}/data
                    for (Path k : kids) if (!active.contains(k.getFileName().toString().toLowerCase(Locale.ROOT)) && !inUse(k, keep)) out.add(k);
                } else out.add(e);
            }
        }
        if (ytTemp != null && !ytBusy && Files.isDirectory(ytTemp)) { Set<Path> resumable = yt.resumableFiles(); for (Path e : list(ytTemp)) if (!resumable.contains(e.toAbsolutePath().normalize())) out.add(e); }
        return out;
    }

    private static boolean isHash(String n) { return n.matches("(?i)[0-9a-f]{40}"); }

    /** True when the path is, or holds, something a download or a finished entry points at. */
    private static boolean inUse(Path p, Set<Path> keep) {
        for (Path k : keep) if (k.startsWith(p)) return true;
        return false;
    }

    private static List<Path> list(Path dir) {
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.toAbsolutePath().normalize()).toList(); }
        catch (IOException e) { return List.of(); }
    }

    private static long size(Path p) {
        try (Stream<Path> s = Files.walk(p)) { return s.filter(Files::isRegularFile).mapToLong(f -> { try { return Files.size(f); } catch (IOException e) { return 0; } }).sum(); }
        catch (IOException e) { return 0; }
    }

    private static void deleteTree(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path f : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }
}
