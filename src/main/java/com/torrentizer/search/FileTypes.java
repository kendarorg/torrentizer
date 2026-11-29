package com.torrentizer.search;

import com.torrentizer.model.SearchResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** File type groups: each is a list of extensions plus indexer category keywords. */
public final class FileTypes {
    public record Group(String id, String label, List<String> extensions, List<String> categories) {
        /** True if the indexer category or an extension visible in the title matches. */
        public boolean matches(String category, String title) {
            if (category != null) {
                String c = category.toLowerCase(Locale.ROOT);
                for (String k : categories) if (c.contains(k)) return true;
            }
            return title != null && hasExtension(title, extensions);
        }
    }

    public static final List<Group> ALL = List.of(
            new Group("video", "Videos", List.of("mkv", "mp4", "avi", "mov", "wmv", "m4v", "mpg", "mpeg", "ts", "webm", "flv", "m2ts", "iso"),
                    List.of("movies", "tv", "video", "anime", "xxx")),
            new Group("audio", "Audio", List.of("mp3", "flac", "wav", "aac", "ogg", "m4a", "opus", "wma", "ape", "alac"),
                    List.of("audio", "music")),
            new Group("archives", "Compressed archives", List.of("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz"), List.of()),
            new Group("images", "Images", List.of("jpg", "jpeg", "png", "gif", "bmp", "tiff", "webp", "psd", "raw"),
                    List.of("images", "photo")),
            new Group("documents", "Documents", List.of("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "odt", "rtf"), List.of()),
            new Group("software", "Software", List.of("exe", "msi", "dmg", "apk", "deb", "rpm", "pkg", "appimage"),
                    List.of("pc", "apps", "software", "console", "games")),
            new Group("ebooks", "Ebooks", List.of("epub", "mobi", "azw3", "cbz", "cbr", "djvu", "pdf"),
                    List.of("books", "ebook", "comics")));

    private FileTypes() {}

    public static Group byId(String id) {
        for (Group g : ALL) if (g.id().equals(id)) return g;
        return null;
    }

    /** Groups for the given ids; unknown ids are ignored. */
    public static List<Group> select(List<String> ids) {
        List<Group> out = new ArrayList<>();
        if (ids != null) for (String id : ids) {
            Group g = byId(id == null ? "" : id.toLowerCase(Locale.ROOT));
            if (g != null && !out.contains(g)) out.add(g);
        }
        return out;
    }

    public static boolean matchesAny(List<Group> groups, SearchResult r) {
        if (groups.isEmpty()) return true;
        for (Group g : groups) if (g.matches(r.category(), r.name())) return true;
        return false;
    }

    /** True if any of the file names has an extension of one of the groups (used by the later content check). */
    public static boolean filesMatchAny(List<Group> groups, List<String> files) {
        if (groups.isEmpty()) return true;
        for (String f : files) {
            String e = com.torrentizer.util.Kinds.ext(f);
            for (Group g : groups) if (g.extensions().contains(e)) return true;
        }
        return false;
    }

    private static boolean hasExtension(String title, List<String> exts) {
        String t = title.toLowerCase(Locale.ROOT);
        for (String e : exts) if (Pattern.compile("\\." +Pattern.quote(e) + "(?![\\p{L}\\p{N}])").matcher(t).find()) return true;
        return false;
    }

}
