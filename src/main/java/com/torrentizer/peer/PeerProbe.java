package com.torrentizer.peer;

import com.torrentizer.tracker.Bencode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One probe of one peer: handshake, BEP 10 extension handshake, optionally the metadata (BEP 9, verified against the
 * info hash), and the peer's piece availability. The connection is always reset afterwards (no TIME_WAIT sockets).
 */
public final class PeerProbe {
    private static final int OUR_UT_METADATA = 1;
    /** How long a finished probe lingers for the peer's first ut_pex message, when the peer supports it. */
    private static final long PEX_WAIT_MS = 1500;

    /** @param knownPieces piece count if metadata is already known (-1 otherwise); wantMetadata: this probe should fetch it. */
    public record Params(InetSocketAddress address, String infoHash, byte[] peerId, int knownPieces, boolean wantMetadata,
                         int connectTimeoutMs, int readTimeoutMs, int sessionTimeoutMs) {}

    public enum Status {
        /** TCP connect failed or timed out. */
        UNREACHABLE,
        /** Connected, but no valid handshake for this info hash. */
        BAD_HANDSHAKE,
        /** Handshake done; see {@link Outcome#seed}. */
        REACHABLE,
        /** The peer sent metadata that does not verify. */
        BAD_DATA
    }

    /**
     * @param seed confirmed complete (have-all, or a full bitfield for the known piece count)
     * @param bits the bitfield as received, when its completeness could not be judged yet (piece count unknown)
     * @param info verified metadata fetched by this probe, or null
     * @param pex peers the remote peer told us about with ut_pex (never null)
     */
    public record Outcome(Status status, boolean seed, Bitfield bits, TorrentInfo info, String error, List<InetSocketAddress> pex) {
        public Outcome(Status status, boolean seed, Bitfield bits, TorrentInfo info, String error) {
            this(status, seed, bits, info, error, List.of());
        }
    }

    private PeerProbe() {}

    public static Outcome run(Params p) {
        byte[] hash = HexFormat.of().parseHex(p.infoHash());
        PeerConnection conn;
        try {
            conn = PeerConnection.open(p.address(), hash, p.peerId(), p.connectTimeoutMs(), p.readTimeoutMs());
        } catch (PeerConnection.HandshakeException e) {
            return new Outcome(Status.BAD_HANDSHAKE, false, null, null, e.getMessage());
        } catch (IOException e) {
            return new Outcome(Status.UNREACHABLE, false, null, null, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
        try {
            return session(conn, p);
        } finally {
            conn.abort();
        }
    }

    private static Outcome session(PeerConnection conn, Params p) {
        int pieces = p.knownPieces();
        Bitfield bits = null;
        boolean haveAll = false, haveState = false, extHandshake = false, metaUnavailable = false;
        boolean needMeta = p.wantMetadata() && conn.supportsExtensions();
        int remoteUtMetadata = 0, remoteUtPex = 0;
        long pexDeadline = 0;
        List<InetSocketAddress> pex = new ArrayList<>();
        MetadataTransfer xfer = null;
        TorrentInfo info = null;
        String error = null;
        long deadline = System.currentTimeMillis() + p.sessionTimeoutMs();
        try {
            if (conn.supportsExtensions()) {
                Map<String, Object> hs = new LinkedHashMap<>();
                hs.put("m", Map.of("ut_metadata", OUR_UT_METADATA, Pex.NAME, Pex.OUR_ID));
                hs.put("v", "Torrentizer");
                conn.sendExtended(0, Bencode.encode(hs));
            }
            while (true) {
                long now = System.currentTimeMillis();
                long end = deadline;
                if (haveState && (!needMeta || info != null || metaUnavailable)) {
                    // done, except that a peer supporting ut_pex gets a short moment to tell us about other peers
                    if (remoteUtPex <= 0 || !pex.isEmpty()) break;
                    if (pexDeadline == 0) pexDeadline = now + PEX_WAIT_MS;
                    end = Math.min(end, pexDeadline);
                }
                long left = end - now;
                if (left <= 0) break;
                conn.setReadTimeout((int) Math.min(left, p.readTimeoutMs()));
                Message m = conn.read();
                switch (m.id()) {
                    case Message.BITFIELD -> { bits = Bitfield.ofPayload(m.payload()); haveState = true; }
                    case Message.HAVE_ALL -> { haveAll = true; haveState = true; }
                    case Message.HAVE_NONE -> haveState = true;
                    case Message.HAVE -> {
                        if (bits != null && m.payload().length == 4) {
                            bits.set(((m.payload()[0] & 0xff) << 24) | ((m.payload()[1] & 0xff) << 16) | ((m.payload()[2] & 0xff) << 8) | (m.payload()[3] & 0xff));
                        }
                    }
                    case Message.EXTENDED -> {
                        byte[] pl = m.payload();
                        if (pl.length == 0) break;
                        byte[] body = java.util.Arrays.copyOfRange(pl, 1, pl.length);
                        if (pl[0] == 0) {
                            extHandshake = true;
                            Object v = Bencode.decode(body);
                            long size = 0;
                            if (v instanceof Map<?, ?> hm) {
                                if (hm.get("m") instanceof Map<?, ?> mm) {
                                    remoteUtMetadata = (int) Bencode.num(mm.get("ut_metadata"), 0);
                                    remoteUtPex = (int) Bencode.num(mm.get(Pex.NAME), 0);
                                }
                                size = Bencode.num(hm.get("metadata_size"), 0);
                            }
                            if (needMeta) {
                                if (remoteUtMetadata <= 0 || size <= 0 || size > TorrentInfo.MAX_METADATA) metaUnavailable = true;
                                else {
                                    xfer = new MetadataTransfer((int) size);
                                    for (int i = 0; i < xfer.pieces(); i++) conn.sendExtended(remoteUtMetadata, MetadataTransfer.request(i));
                                }
                            }
                        } else if (pl[0] == Pex.OUR_ID) {
                            try { pex.addAll(Pex.parse(body)); } catch (IOException ignored) { /* garbage PEX is ignored */ }
                        } else if (pl[0] == OUR_UT_METADATA && xfer != null && !xfer.complete()) {
                            try {
                                if (xfer.onMessage(body)) {
                                    info = TorrentInfo.parse(xfer.bytes(), p.infoHash());
                                    pieces = info.pieces();
                                }
                            } catch (IOException e) {
                                if (e.getMessage() != null && e.getMessage().startsWith("peer rejected")) metaUnavailable = true;
                                else return new Outcome(Status.BAD_DATA, false, null, null, e.getMessage(), pex);
                            }
                        }
                    }
                    default -> { /* choke, unchoke, interest, requests: nothing to do while probing */ }
                }
            }
        } catch (SocketTimeoutException e) {
            error = "no further data";
        } catch (IOException e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        boolean seed = haveAll || (bits != null && pieces > 0 && bits.complete(pieces));
        return new Outcome(Status.REACHABLE, seed, seed || bits == null ? null : bits, info, error, pex);
    }
}
