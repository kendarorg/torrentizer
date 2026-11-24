package com.torrentizer.util;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Guesses what a torrent contains: video | audio | software | ebook | iso | other | unknown. */
public final class Kinds {
    public static final List<String> CHOICES = List.of("any", "video", "audio", "software", "ebook", "iso");
    private static final Set<String> VIDEO = Set.of("mkv", "mp4", "avi", "mov", "wmv", "m4v", "mpg", "mpeg", "ts", "webm", "flv", "m2ts");
    private static final Set<String> ISO = Set.of("iso", "img");
    private static final Set<String> AUDIO = Set.of("mp3", "flac", "wav", "aac", "ogg", "m4a", "opus", "wma", "ape", "alac");
    private static final Set<String> SOFT = Set.of("exe", "msi", "dmg", "apk", "deb", "rpm", "pkg", "appimage", "zip", "rar", "7z");
    private static final Set<String> BOOK = Set.of("epub", "pdf", "mobi", "azw3", "cbz", "cbr", "djvu", "txt");
    /** Executable-like files that are suspicious inside anything that is not software. */
    private static final Set<String> DANGEROUS = Set.of("exe", "scr", "bat", "cmd", "msi", "vbs", "jar", "lnk", "com", "ps1");
    private static final Pattern ISO_NAME = Pattern.compile("(?i)\\b(iso|img)\\b");
    private static final Pattern VIDEO_NAME = Pattern.compile("(?i)\\bS\\d{1,2}E\\d{1,2}\\b|\\b(480p|720p|1080p|2160p|4k|x264|x265|h264|hevc|bluray|brrip|webrip|web-dl|hdtv|dvdrip)\\b");
    private static final Pattern AUDIO_NAME = Pattern.compile("(?i)\\b(flac|mp3|discography|album|320kbps|v0)\\b");
    private static final Pattern SOFT_NAME = Pattern.compile("(?i)\\b(setup|crack|keygen|patch|portable|installer|activator)\\b");
    private static final Pattern BOOK_NAME = Pattern.compile("(?i)\\b(epub|pdf|mobi|ebook|e-book)\\b");

    private Kinds() {}

    public static String ext(String path) {
        int i = path.lastIndexOf('.');
        return i < 0 || i == path.length() - 1 ? "" : path.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    /** Kind of the first recognised extension, preferring video > audio > ebook > software. */
    public static String fromFiles(List<String> files) {
        boolean i = false, v = false, a = false, b = false, s = false;
        for (String f : files) {
            String e = ext(f);
            i |= ISO.contains(e); v |= VIDEO.contains(e); a |= AUDIO.contains(e); b |= BOOK.contains(e); s |= SOFT.contains(e);
        }
        return i ? "iso" : v ? "video" : a ? "audio" : b ? "ebook" : s ? "software" : "other";
    }

    public static String fromName(String name) {
        if (name == null) return "unknown";
        if (ISO_NAME.matcher(name).find()) return "iso";
        if (VIDEO_NAME.matcher(name).find()) return "video";
        if (SOFT_NAME.matcher(name).find()) return "software";
        if (AUDIO_NAME.matcher(name).find()) return "audio";
        if (BOOK_NAME.matcher(name).find()) return "ebook";
        return "unknown";
    }

    /** First suspicious executable file name, or null. */
    public static String dangerous(List<String> files) {
        for (String f : files) if (DANGEROUS.contains(ext(f))) return f.substring(Math.max(f.lastIndexOf('/'), f.lastIndexOf('\\')) + 1);
        return null;
    }
}
