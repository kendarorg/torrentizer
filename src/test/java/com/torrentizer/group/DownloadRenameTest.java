package com.torrentizer.group;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DownloadRenameTest {
    @TempDir Path dir;

    @Test
    void sanitizeRemovesIllegalCharacters() {
        assertEquals("My Show 1080p", DownloadRename.sanitize("  My <Show>: \"1080p\"/?  "));
        assertEquals("ab", DownloadRename.sanitize("a\\b|*"));
        assertEquals("", DownloadRename.sanitize("<>:"));
    }

    @Test
    void singleFileKeepsItsExtension() throws Exception {
        Path f = Files.writeString(dir.resolve("torrent.name.mkv"), "x");
        Path to = DownloadRename.apply(dir, "My: Movie?");
        assertEquals(dir.resolve("My Movie.mkv"), to);
        assertFalse(Files.exists(f));
        assertTrue(Files.exists(to));
    }

    @Test
    void fileWithoutExtensionIsRenamedWhole() throws Exception {
        Files.writeString(dir.resolve("data"), "x");
        assertEquals(dir.resolve("Album"), DownloadRename.apply(dir, "Album"));
    }

    @Test
    void multiFileFolderIsRenamed() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("torrent.folder"));
        Files.writeString(folder.resolve("a.txt"), "x");
        Path to = DownloadRename.apply(dir, "Box Set");
        assertEquals(dir.resolve("Box Set"), to);
        assertTrue(Files.exists(to.resolve("a.txt")));
    }

    @Test
    void alreadyNamedIsUnchanged() throws Exception {
        Path f = Files.writeString(dir.resolve("Movie.mkv"), "x");
        assertEquals(f, DownloadRename.apply(dir, "Movie"));
    }

    @Test
    void refusesUnusableNameAndAmbiguousDirectory() throws Exception {
        Files.writeString(dir.resolve("a.mkv"), "x");
        assertThrows(IllegalArgumentException.class, () -> DownloadRename.apply(dir, "<>"));
        Files.writeString(dir.resolve("b"), "y");
        assertThrows(IllegalStateException.class, () -> DownloadRename.apply(dir, "New"));
    }
}
