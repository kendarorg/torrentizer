package com.torrentizer.group;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Renames the top-level entry of a finished download (its file, or its folder for multi-file torrents) to the group's name. */
final class DownloadRename {
    /** Characters Windows does not allow in file names, plus control characters. */
    private static final Pattern NOT_ALLOWED = Pattern.compile("[<>:\"/\\\\|?*\\x00-\\x1F]");

    private DownloadRename() {}

    /** The name with the characters a file name cannot contain removed, and surrounding spaces trimmed. */
    static String sanitize(String name) {
        return name == null ? "" : NOT_ALLOWED.matcher(name).replaceAll("").trim();
    }

    /**
     * Renames the only entry of {@code dir} to the sanitized group name, keeping a file's extension.
     * @return the new path
     * @throws IllegalArgumentException if the name has no usable characters
     * @throws IllegalStateException if {@code dir} does not hold exactly one entry
     * @throws FileAlreadyExistsException if the target name is taken
     */
    static Path apply(Path dir, String groupName) throws IOException {
        String base = sanitize(groupName);
        if (base.isEmpty() || base.equals(".") || base.equals("..")) throw new IllegalArgumentException("group name has no usable characters");
        List<Path> entries;
        try (Stream<Path> s = Files.list(dir)) { entries = s.toList(); }
        if (entries.size() != 1) throw new IllegalStateException("expected one top-level entry in " + dir + ", found " + entries.size());
        Path top = entries.get(0);
        String ext = "";
        if (Files.isRegularFile(top)) {
            String fn = top.getFileName().toString();
            int dot = fn.lastIndexOf('.');
            if (dot > 0) ext = fn.substring(dot);
        }
        Path target = dir.resolve(base + ext);
        if (target.equals(top)) return top;
        if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
        return Files.move(top, target);
    }

    /** Renames the file or folder {@code entry} to the sanitized group name, keeping a file's extension. Returns the new path. */
    static Path applyEntry(Path entry, String groupName) throws IOException {
        String base = sanitize(groupName);
        if (base.isEmpty() || base.equals(".") || base.equals("..")) throw new IllegalArgumentException("group name has no usable characters");
        String ext = "";
        if (Files.isRegularFile(entry)) {
            String fn = entry.getFileName().toString();
            int dot = fn.lastIndexOf('.');
            if (dot > 0) ext = fn.substring(dot);
        }
        Path target = entry.resolveSibling(base + ext);
        if (target.equals(entry)) return entry;
        if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
        return Files.move(entry, target);
    }

    /**
     * Moves a file or folder into {@code into}, keeping its name. Across file systems (Docker volumes) it is copied first and
     * the original deleted only once the copy is complete; a failed copy is removed and the original left in place.
     * @throws FileAlreadyExistsException if the name is taken in {@code into}
     */
    static Path moveInto(Path src, Path into) throws IOException {
        Files.createDirectories(into);
        Path target = into.resolve(src.getFileName().toString());
        if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
        try {
            return Files.move(src, target);
        } catch (IOException sameFsFailed) {
            // not on the same file system (or refused): copy the tree, then delete the original
        }
        try (Stream<Path> w = Files.walk(src)) {
            for (Path p : w.toList()) {
                Path t = target.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t);
            }
        } catch (IOException e) {
            deleteTree(target);
            throw e;
        }
        deleteTree(src);
        return target;
    }

    /** Deletes the folder if it is empty; a folder with anything left in it is kept. */
    static void removeIfEmpty(Path dir) {
        try { Files.deleteIfExists(dir); } catch (IOException ignored) { /* not empty: not ours to delete */ }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> w = Files.walk(p)) {
            for (Path x : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(x);
        }
    }
}
