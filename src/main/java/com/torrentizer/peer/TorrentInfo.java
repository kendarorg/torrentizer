package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The parsed and verified info dictionary of a torrent: the real file list the content check looks at. */
public record TorrentInfo(String name, List<FileEntry> files, long totalSize, int pieceLength, int pieces, byte[] raw) {
    public record FileEntry(String path, long length) {}

    public static final int MAX_METADATA = 16 << 20;
    private static final int MAX_FILES = 200_000;

    public List<String> paths() { return files.stream().map(FileEntry::path).toList(); }

    /** The concatenated 20-byte SHA-1 piece hashes. */
    public byte[] pieceHashes() {
        try {
            return (byte[]) ((Map<?, ?>) Bencode.decode(raw)).get("pieces");
        } catch (IOException | RuntimeException e) { // parse() already accepted these bytes
            throw new IllegalStateException(e);
        }
    }

    public static String sha1Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Verifies the SHA-1 of the bytes against the info hash, then parses. @throws IOException if mismatched or malformed. */
    @SuppressWarnings("unchecked")
    public static TorrentInfo parse(byte[] raw, String infoHashHex) throws IOException {
        if (!sha1Hex(raw).equals(infoHashHex.toLowerCase(Locale.ROOT))) throw new IOException("metadata does not match the info hash");
        Object o = Bencode.decode(raw);
        if (!(o instanceof Map<?, ?> m0)) throw new IOException("info dictionary expected");
        Map<String, Object> m = (Map<String, Object>) m0;
        String name = Bencode.str(m.get("name"));
        if (name == null) name = "";
        long plen = Bencode.num(m.get("piece length"), 0);
        if (!(m.get("pieces") instanceof byte[] pieces) || pieces.length == 0 || pieces.length % 20 != 0) throw new IOException("no v1 piece hashes");
        if (plen <= 0 || plen > Integer.MAX_VALUE) throw new IOException("bad piece length");
        List<FileEntry> files = new ArrayList<>();
        long total = 0;
        if (m.get("files") instanceof List<?> fl) {
            if (fl.size() > MAX_FILES) throw new IOException("too many files");
            for (Object f : fl) {
                if (!(f instanceof Map<?, ?> fm)) throw new IOException("bad file entry");
                long len = Bencode.num(fm.get("length"), -1);
                if (len < 0 || !(fm.get("path") instanceof List<?> pl) || pl.isEmpty()) throw new IOException("bad file entry");
                StringBuilder p = new StringBuilder(name);
                for (Object e : pl) {
                    String part = Bencode.str(e);
                    if (part == null) throw new IOException("bad file path");
                    if (p.length() > 0) p.append('/');
                    p.append(part);
                }
                files.add(new FileEntry(p.toString(), len));
                total += len;
                if (total < 0) throw new IOException("size overflow");
            }
            if (files.isEmpty()) throw new IOException("no files");
        } else {
            long len = Bencode.num(m.get("length"), -1);
            if (len < 0) throw new IOException("no files");
            files.add(new FileEntry(name, len));
            total = len;
        }
        long needed = (total + plen - 1) / plen;
        if (needed != pieces.length / 20) throw new IOException("piece count does not match total size");
        return new TorrentInfo(name, List.copyOf(files), total, (int) plen, pieces.length / 20, raw);
    }

    @Override
    public String toString() { return name + " (" + files.size() + " files, " + totalSize + " bytes)"; }

    /** Builds an info dictionary (used by tests and tools). Paths are "name/rel/path" for multi-file torrents. */
    public static byte[] build(String name, long pieceLength, List<FileEntry> files, byte[] pieceHashes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("piece length", pieceLength);
        m.put("pieces", pieceHashes);
        if (files.size() == 1 && files.get(0).path().equals(name)) m.put("length", files.get(0).length());
        else {
            List<Object> fl = new ArrayList<>();
            for (FileEntry f : files) {
                String rel = f.path().startsWith(name + "/") ? f.path().substring(name.length() + 1) : f.path();
                fl.add(Map.of("length", f.length(), "path", List.of(rel.split("/"))));
            }
            m.put("files", fl);
        }
        return Bencode.encode(m);
    }
}
