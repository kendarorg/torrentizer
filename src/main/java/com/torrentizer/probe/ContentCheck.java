package com.torrentizer.probe;

import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.search.FileTypes;
import com.torrentizer.util.Kinds;
import com.torrentizer.util.Sizes;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Judges the real file list of a torrent once its metadata arrived: sane sizes and paths, no executables or
 * password-protected archives where none belong, and the group's file type and size filters.
 * Password protection cannot be seen in the metadata; the signs are file names that carry the password hint.
 */
public final class ContentCheck {
    /** @param minBytes/maxBytes 0 = no bound; fileTypes: ids of {@link FileTypes}. */
    public record Rules(List<String> fileTypes, long minBytes, long maxBytes, String title) {}

    public record Result(boolean ok, String reason) {
        static final Result OK = new Result(true, null);
        static Result reject(String reason) { return new Result(false, reason); }
    }

    private static final long MAX_TOTAL = 20L << 40;
    private static final Set<String> ARCHIVES = Set.of("zip", "rar", "7z", "gz", "tar", "bz2", "xz", "tgz", "r00", "001");
    private static final Pattern PASSWORD_HINT = Pattern.compile("(?i)\\b(pass(word|wort|wd)?|pw|unlock)\\b");

    private ContentCheck() {}

    public static Result check(TorrentInfo info, Rules rules) {
        if (info.files().isEmpty()) return Result.reject("no files");
        if (info.totalSize() <= 0) return Result.reject("empty torrent (total size 0)");
        if (info.totalSize() > MAX_TOTAL) return Result.reject("implausible total size " + Sizes.format(info.totalSize()));
        for (TorrentInfo.FileEntry f : info.files()) {
            String p = f.path();
            if (p.isBlank() || p.startsWith("/") || p.startsWith("\\") || p.matches("(?s)^[A-Za-z]:.*") || java.util.Arrays.asList(p.split("[/\\\\]")).contains(".."))
                return Result.reject("unsafe file path: " + p);
        }
        if (rules.minBytes() > 0 && info.totalSize() < rules.minBytes())
            return Result.reject("total size " + Sizes.format(info.totalSize()) + " is below the minimum " + Sizes.format(rules.minBytes()));
        if (rules.maxBytes() > 0 && info.totalSize() > rules.maxBytes())
            return Result.reject("total size " + Sizes.format(info.totalSize()) + " is above the maximum " + Sizes.format(rules.maxBytes()));

        List<String> paths = info.paths();
        List<FileTypes.Group> groups = FileTypes.select(rules.fileTypes());
        if (!FileTypes.filesMatchAny(groups, paths))
            return Result.reject("no file matches the selected file types (" + String.join(", ", rules.fileTypes()) + ")");

        boolean softwareOk = groups.stream().anyMatch(g -> g.id().equals("software")) || "software".equals(Kinds.fromName(rules.title()))
                || "software".equals(Kinds.fromName(info.name()));
        if (!softwareOk) {
            String bad = Kinds.dangerous(paths);
            if (bad != null) return Result.reject("contains executable " + bad);
        }

        String wanted = Kinds.fromName(rules.title());
        if ((wanted.equals("video") || wanted.equals("audio")) && groups.stream().noneMatch(g -> g.id().equals("archives"))) {
            String got = Kinds.fromFiles(paths);
            boolean hasMedia = paths.stream().anyMatch(p -> {
                String e = Kinds.ext(p);
                return FileTypes.byId(wanted).extensions().contains(e);
            });
            if (!hasMedia && !got.equals(wanted)) return Result.reject("title says " + wanted + " but the files contain none");
        }

        boolean archivesOk = groups.stream().anyMatch(g -> g.id().equals("archives"));
        long archives = paths.stream().filter(p -> ARCHIVES.contains(Kinds.ext(p))).count();
        if (archives > 0 && !archivesOk) {
            for (String p : paths) {
                String name = p.substring(Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\')) + 1);
                String e = Kinds.ext(name);
                boolean hintFile = e.equals("txt") || e.equals("url") || e.equals("nfo") || ARCHIVES.contains(e);
                if (hintFile && PASSWORD_HINT.matcher(name.replace('_', ' ').replace('.', ' ')).find()) return Result.reject("password-protected archive suspected: " + name);
            }
            if (PASSWORD_HINT.matcher(info.name().replace('_', ' ').replace('.', ' ')).find()) return Result.reject("password-protected archive suspected: " + info.name());
        }
        return Result.OK;
    }
}
