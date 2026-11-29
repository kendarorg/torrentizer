package com.torrentizer.download;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileMapTest {
    @TempDir Path dir;

    @Test void pieceSizesAndCounts() {
        FileMap m = new FileMap(new long[]{100, 50}, 64);
        assertEquals(3, m.pieces());
        assertEquals(64, m.pieceSize(0));
        assertEquals(22, m.pieceSize(2));
        assertThrows(IllegalArgumentException.class, () -> m.pieceSize(3));
    }

    @Test void aRangeInsideOneFileIsOneSegment() {
        FileMap m = new FileMap(new long[]{100, 50}, 64);
        assertEquals(List.of(new FileMap.Segment(0, 10, 20)), m.segments(10, 20));
        assertEquals(List.of(new FileMap.Segment(1, 0, 50)), m.segments(100, 50));
    }

    @Test void aBlockAcrossFileBoundariesIsSplitAtTheOffsets() {
        FileMap m = new FileMap(new long[]{100, 0, 30, 50}, 64);
        // piece 1 is stream bytes 64..127: 36 bytes of file 0, the empty file skipped, 28 bytes of file 2
        assertEquals(List.of(new FileMap.Segment(0, 64, 36), new FileMap.Segment(2, 0, 28)), m.block(1, 0, 64));
        // a block of piece 1 that straddles the first boundary
        assertEquals(List.of(new FileMap.Segment(0, 90, 10), new FileMap.Segment(2, 0, 5)), m.block(1, 26, 15));
        // a range over three files
        assertEquals(List.of(new FileMap.Segment(0, 99, 1), new FileMap.Segment(2, 0, 30), new FileMap.Segment(3, 0, 5)), m.segments(99, 36));
    }

    @Test void outOfRangeIsRejected() {
        FileMap m = new FileMap(new long[]{100, 50}, 64);
        assertThrows(IllegalArgumentException.class, () -> m.segments(140, 11));
        assertThrows(IllegalArgumentException.class, () -> m.block(2, 0, 23));
        assertThrows(IllegalArgumentException.class, () -> m.segments(-1, 1));
    }

    @Test void piecesSpanningFilesAreWrittenAndReadBackAtTheRightOffsets() throws IOException {
        TestTorrent t = TestTorrent.of("multi", 32768, 50_000, 0, 7_001, 90_000);
        try (PieceStorage st = new PieceStorage(t.info(), dir)) {
            st.prepare();
            // write in reverse order, in 5000 byte chunks that cross file boundaries
            for (int p = t.pieces() - 1; p >= 0; p--) {
                byte[] piece = t.piece(p);
                for (int off = 0; off < piece.length; off += 5000) {
                    st.write(p, off, Arrays.copyOfRange(piece, off, Math.min(piece.length, off + 5000)));
                }
                assertTrue(st.verifyOnDisk(p));
            }
            assertArrayEquals(t.piece(1), st.read(1, 0, t.piece(1).length));
        }
        assertTrue(t.writtenTo(dir));
        assertEquals(0, Files.size(dir.resolve("multi/d/f1.bin")));
    }

    @Test void missingOrDamagedDataFailsOnDiskVerification() throws IOException {
        TestTorrent t = TestTorrent.of("single", 16384, 40_000);
        try (PieceStorage st = new PieceStorage(t.info(), dir)) {
            assertFalse(st.verifyOnDisk(0));
            st.write(0, 0, t.piece(0));
            assertTrue(st.verifyOnDisk(0));
            st.write(0, 5, new byte[]{1, 2, 3});
            assertFalse(st.verifyOnDisk(0));
            assertFalse(st.verifyOnDisk(2));
        }
    }

    @Test void pathsOutsideTheDownloadDirectoryAreRejected() {
        TestTorrent t = TestTorrent.of("x", 16384, 100, 100);
        var evil = new com.torrentizer.peer.TorrentInfo(t.info().name(), List.of(new com.torrentizer.peer.TorrentInfo.FileEntry("../../evil", 200)),
                200, 16384, 1, t.info().raw());
        assertThrows(IllegalArgumentException.class, () -> new PieceStorage(evil, dir));
    }
}
