package com.torrentizer.probe;

import com.torrentizer.peer.TorrentInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContentCheckTest {
    static TorrentInfo info(String name, long... sizes) {
        return infoOf(name, sizes, null);
    }

    static TorrentInfo infoOf(String name, long[] sizes, String[] paths) {
        List<TorrentInfo.FileEntry> files = new ArrayList<>();
        for (int i = 0; i < sizes.length; i++) files.add(new TorrentInfo.FileEntry(paths == null ? name + "/f" + i : paths[i], sizes[i]));
        return new TorrentInfo(name, files, java.util.Arrays.stream(sizes).sum(), 16384, 1, new byte[0]);
    }

    static TorrentInfo files(String name, String... paths) {
        long[] sizes = new long[paths.length];
        java.util.Arrays.fill(sizes, 100L << 20);
        return infoOf(name, sizes, paths);
    }

    static ContentCheck.Rules rules(String title, long min, long max, String... types) {
        return new ContentCheck.Rules(List.of(types), min, max, title);
    }

    @Test void acceptsPlainVideo() {
        assertTrue(ContentCheck.check(files("Movie 1080p", "Movie/movie.mkv", "Movie/movie.nfo"), rules("Movie 1080p", 0, 0)).ok());
    }

    @Test void rejectsEmptyAndUnsafe() {
        assertFalse(ContentCheck.check(info("x", 0), rules("x", 0, 0)).ok());
        assertTrue(ContentCheck.check(files("x", "x/../../evil.mkv"), rules("x", 0, 0)).reason().startsWith("unsafe"));
        assertTrue(ContentCheck.check(files("x", "/etc/passwd"), rules("x", 0, 0)).reason().startsWith("unsafe"));
        assertTrue(ContentCheck.check(info("x", 1L << 50), rules("x", 0, 0)).reason().contains("implausible"));
    }

    @Test void enforcesSizeRangeOnTheRealTotal() {
        TorrentInfo i = info("Movie", 600L << 20);
        assertTrue(ContentCheck.check(i, rules("Movie", 500L << 20, 700L << 20)).ok());
        assertTrue(ContentCheck.check(i, rules("Movie", 700L << 20, 0)).reason().contains("below the minimum"));
        assertTrue(ContentCheck.check(i, rules("Movie", 0, 500L << 20)).reason().contains("above the maximum"));
    }

    @Test void enforcesFileTypeGroups() {
        TorrentInfo i = files("Album", "Album/a.mp3", "Album/b.mp3");
        assertTrue(ContentCheck.check(i, rules("Album", 0, 0, "audio")).ok());
        assertTrue(ContentCheck.check(i, rules("Album", 0, 0, "video")).reason().contains("selected file types"));
        assertTrue(ContentCheck.check(i, rules("Album", 0, 0, "video", "audio")).ok());
    }

    @Test void rejectsExecutablesUnlessSoftwareBelongs() {
        TorrentInfo i = files("Movie 1080p", "Movie/movie.mkv", "Movie/setup.exe");
        assertTrue(ContentCheck.check(i, rules("Movie 1080p", 0, 0)).reason().contains("executable"));
        TorrentInfo soft = files("Tool setup", "Tool/setup.exe");
        assertTrue(ContentCheck.check(soft, rules("Tool setup", 0, 0)).ok());
        assertTrue(ContentCheck.check(files("Stuff", "Stuff/a.exe"), rules("Stuff", 0, 0, "software")).ok());
    }

    @Test void rejectsTitleThatPromisesVideoButHasNone() {
        TorrentInfo i = files("Show S01E01 1080p", "Show/readme.txt", "Show/info.zip");
        assertTrue(ContentCheck.check(i, rules("Show S01E01 1080p", 0, 0)).reason().contains("none"));
    }

    @Test void rejectsSuspectedPasswordProtectedArchives() {
        TorrentInfo i = files("Movie 1080p", "Movie/movie.part1.rar", "Movie/PASSWORD.txt", "Movie/movie.mkv");
        assertTrue(ContentCheck.check(i, rules("Movie 1080p", 0, 0)).reason().contains("password"));
        // archives wanted explicitly: not judged by name
        assertTrue(ContentCheck.check(i, rules("Movie", 0, 0, "archives")).ok());
        // an archive set without any hint is fine
        assertTrue(ContentCheck.check(files("Movie 1080p", "Movie/movie.part1.rar", "Movie/movie.part2.rar", "Movie/movie.mkv"), rules("Movie 1080p", 0, 0)).ok());
        // "passport" is not a password hint
        assertTrue(ContentCheck.check(files("Photos", "Photos/passport.zip", "Photos/a.jpg"), rules("Photos", 0, 0)).ok());
    }
}
