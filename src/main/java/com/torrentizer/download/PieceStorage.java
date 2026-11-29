package com.torrentizer.download;

import com.torrentizer.peer.TorrentInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.Stream;

/** The torrent's files on disk: reads and writes pieces at the right offsets, including pieces that span files. */
public final class PieceStorage implements AutoCloseable {
    private final TorrentInfo info;
    private final Path root;
    private final FileMap map;
    private final FileChannel[] channels;
    private final byte[] hashes;

    /** @param root directory the torrent's paths (which start with the torrent name for multi-file torrents) are placed in. */
    public PieceStorage(TorrentInfo info, Path root) {
        this.info = info;
        this.root = root.toAbsolutePath().normalize();
        this.map = new FileMap(info);
        this.channels = new FileChannel[info.files().size()];
        this.hashes = info.pieceHashes();
        for (TorrentInfo.FileEntry f : info.files()) path(f); // reject unsafe paths up front
    }

    public FileMap map() { return map; }

    public Path path(TorrentInfo.FileEntry f) {
        Path p = root.resolve(f.path()).normalize();
        if (!p.startsWith(root) || p.equals(root)) throw new IllegalArgumentException("unsafe file path: " + f.path());
        return p;
    }

    private synchronized FileChannel channel(int file, boolean create) throws IOException {
        if (channels[file] != null) return channels[file];
        Path p = path(info.files().get(file));
        if (!create && !Files.isRegularFile(p)) return null;
        Files.createDirectories(p.getParent());
        channels[file] = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        return channels[file];
    }

    /** Creates the empty files of the torrent: no piece ever touches them. */
    public void prepare() throws IOException {
        for (int i = 0; i < info.files().size(); i++) if (info.files().get(i).length() == 0) channel(i, true);
    }

    /** Writes data at the offset of a piece. */
    public void write(int piece, int begin, byte[] data) throws IOException {
        int done = 0;
        for (FileMap.Segment s : map.block(piece, begin, data.length)) {
            ByteBuffer buf = ByteBuffer.wrap(data, done, s.length());
            FileChannel ch = channel(s.file(), true);
            long pos = s.fileOffset();
            while (buf.hasRemaining()) pos += ch.write(buf, pos);
            done += s.length();
        }
    }

    /** Reads a block; a missing or short file is an IOException. */
    public byte[] read(int piece, int begin, int length) throws IOException {
        byte[] out = new byte[length];
        int done = 0;
        for (FileMap.Segment s : map.block(piece, begin, length)) {
            FileChannel ch = channel(s.file(), false);
            if (ch == null) throw new IOException("file missing");
            ByteBuffer buf = ByteBuffer.wrap(out, done, s.length());
            long pos = s.fileOffset();
            while (buf.hasRemaining()) {
                int n = ch.read(buf, pos);
                if (n < 0) throw new IOException("file too short");
                pos += n;
            }
            done += s.length();
        }
        return out;
    }

    public boolean matches(int piece, byte[] data) {
        return Arrays.equals(sha1(data), 0, 20, hashes, piece * 20, piece * 20 + 20);
    }

    /** Re-reads the piece from disk and checks its hash; false if missing, short or wrong. */
    public boolean verifyOnDisk(int piece) {
        try {
            return matches(piece, read(piece, 0, map.pieceSize(piece)));
        } catch (IOException e) {
            return false;
        }
    }

    public static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Closes the files; the data stays. */
    @Override
    public synchronized void close() {
        for (int i = 0; i < channels.length; i++) {
            if (channels[i] == null) continue;
            try { channels[i].close(); } catch (IOException ignored) {}
            channels[i] = null;
        }
    }

    /** Deletes the torrent's files, then the directories under the torrent name that are left empty. */
    public void delete() {
        close();
        try {
            for (TorrentInfo.FileEntry f : info.files()) Files.deleteIfExists(path(f));
            Path top = root.resolve(info.name()).normalize();
            if (top.startsWith(root) && !top.equals(root) && Files.isDirectory(top)) {
                try (Stream<Path> w = Files.walk(top)) {
                    for (Path d : w.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).toList()) {
                        try { Files.deleteIfExists(d); } catch (IOException ignored) { /* not empty: not ours */ }
                    }
                }
            }
        } catch (IOException ignored) { /* best effort */ }
    }
}
