package com.torrentizer.download;

import com.torrentizer.peer.TorrentInfo;

import java.util.ArrayList;
import java.util.List;

/** Maps byte ranges of the torrent's single logical stream (pieces) onto the files, which are laid out back to back. */
public final class FileMap {
    /** {@code length} bytes at {@code fileOffset} of file number {@code file}. */
    public record Segment(int file, long fileOffset, int length) {}

    private final long[] starts;
    private final long[] lengths;
    private final long total;
    private final int pieceLength;

    public FileMap(TorrentInfo info) {
        this(info.files().stream().mapToLong(TorrentInfo.FileEntry::length).toArray(), info.pieceLength());
    }

    public FileMap(long[] fileLengths, int pieceLength) {
        this.lengths = fileLengths.clone();
        this.starts = new long[lengths.length];
        long t = 0;
        for (int i = 0; i < lengths.length; i++) { starts[i] = t; t += lengths[i]; }
        this.total = t;
        this.pieceLength = pieceLength;
    }

    public long total() { return total; }

    public int pieceLength() { return pieceLength; }

    public int pieces() { return (int) ((total + pieceLength - 1) / pieceLength); }

    /** Length of the piece: the last one is usually shorter. */
    public int pieceSize(int piece) {
        if (piece < 0 || piece >= pieces()) throw new IllegalArgumentException("no piece " + piece);
        return (int) Math.min(pieceLength, total - (long) piece * pieceLength);
    }

    /** The file ranges that cover {@code length} bytes from {@code offset} of the stream; empty files are skipped. */
    public List<Segment> segments(long offset, int length) {
        if (offset < 0 || length < 0 || offset + length > total) throw new IllegalArgumentException("range outside the torrent");
        List<Segment> out = new ArrayList<>();
        if (lengths.length == 0) return out;
        int lo = 0, hi = lengths.length - 1;
        while (lo < hi) { // last file whose start <= offset
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= offset) lo = mid; else hi = mid - 1;
        }
        long pos = offset;
        int left = length;
        for (int f = lo; f < lengths.length && left > 0; f++) {
            long within = pos - starts[f];
            if (lengths[f] == 0 || within >= lengths[f]) continue;
            int n = (int) Math.min(left, lengths[f] - within);
            out.add(new Segment(f, within, n));
            pos += n;
            left -= n;
        }
        return out;
    }

    /** The file ranges of one block of a piece. */
    public List<Segment> block(int piece, int begin, int length) {
        if (begin < 0 || length < 0 || begin + length > pieceSize(piece)) throw new IllegalArgumentException("block outside the piece");
        return segments((long) piece * pieceLength + begin, length);
    }
}
