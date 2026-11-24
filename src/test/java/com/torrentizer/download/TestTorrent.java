package com.torrentizer.download;

import com.torrentizer.peer.TorrentInfo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

/** A small random torrent for tests: content, files, verified metadata and info hash. */
record TestTorrent(String name, List<TorrentInfo.FileEntry> files, byte[] content, int pieceLength, TorrentInfo info, String hash) {
    /** One file named after the torrent when there is a single size, otherwise name/f0.bin, name/d/f1.bin, ... */
    static TestTorrent of(String name, int pieceLength, long... sizes) {
        List<TorrentInfo.FileEntry> files = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < sizes.length; i++) {
            String path = sizes.length == 1 ? name : name + (i % 2 == 1 ? "/d/" : "/") + "f" + i + ".bin";
            files.add(new TorrentInfo.FileEntry(path, sizes[i]));
            total += sizes[i];
        }
        byte[] content = new byte[(int) total];
        new Random(42).nextBytes(content);
        int pieces = (int) ((total + pieceLength - 1) / pieceLength);
        byte[] hashes = new byte[pieces * 20];
        for (int p = 0; p < pieces; p++) {
            int from = p * pieceLength, to = (int) Math.min(total, (long) from + pieceLength);
            System.arraycopy(PieceStorage.sha1(Arrays.copyOfRange(content, from, to)), 0, hashes, p * 20, 20);
        }
        byte[] raw = TorrentInfo.build(name, pieceLength, files, hashes);
        try {
            String hash = TorrentInfo.sha1Hex(raw);
            return new TestTorrent(name, files, content, pieceLength, TorrentInfo.parse(raw, hash), hash);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    byte[] infoHash() { return HexFormat.of().parseHex(hash); }

    int pieces() { return info.pieces(); }

    byte[] piece(int i) {
        int from = i * pieceLength;
        return Arrays.copyOfRange(content, from, (int) Math.min(content.length, (long) from + pieceLength));
    }

    /** True if every file under root holds exactly its part of the content. */
    boolean writtenTo(Path root) throws IOException {
        long off = 0;
        for (TorrentInfo.FileEntry f : files) {
            Path p = root.resolve(f.path());
            if (!Files.isRegularFile(p) && f.length() > 0) return false;
            byte[] got = Files.isRegularFile(p) ? Files.readAllBytes(p) : new byte[0];
            if (!Arrays.equals(got, Arrays.copyOfRange(content, (int) off, (int) (off + f.length())))) return false;
            off += f.length();
        }
        return true;
    }
}
