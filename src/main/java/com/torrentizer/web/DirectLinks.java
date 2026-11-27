package com.torrentizer.web;

import com.torrentizer.model.SearchResult;
import com.torrentizer.peer.TorrentInfo;
import com.torrentizer.tracker.Bencode;
import com.torrentizer.util.InfoHash;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Turns a pasted magnet link or .torrent URL into a torrent candidate. */
final class DirectLinks {
    private DirectLinks() {}

    static boolean isMagnet(String url) { return url.regionMatches(true, 0, "magnet:", 0, 7); }

    static boolean isTorrentUrl(String url) {
        if (!url.matches("(?i)https?://.+")) return false;
        try { return URI.create(url).getPath().toLowerCase(java.util.Locale.ROOT).endsWith(".torrent"); }
        catch (IllegalArgumentException e) { return false; }
    }

    static SearchResult fromMagnet(String magnet) {
        String hash = InfoHash.fromMagnet(magnet);
        if (hash == null) throw new IllegalArgumentException("the magnet link has no valid info hash");
        String name = null;
        for (String kv : magnet.substring(magnet.indexOf('?') + 1).split("&")) {
            if (kv.regionMatches(true, 0, "dn=", 0, 3)) name = URLDecoder.decode(kv.substring(3), StandardCharsets.UTF_8);
        }
        return SearchResult.of(name == null || name.isBlank() ? hash : name, hash, magnet, null, -1, -1, 0, "direct");
    }

    static SearchResult fromTorrentUrl(String url) throws IOException, InterruptedException {
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build();
        HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).header("User-Agent", "Mozilla/5.0").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() / 100 != 2) throw new IOException("the torrent file could not be fetched: HTTP " + r.statusCode());
        if (r.body().length > TorrentInfo.MAX_METADATA) throw new IOException("the torrent file is too large");
        return fromTorrentFile(r.body());
    }

    static SearchResult fromTorrentFile(byte[] file) throws IOException {
        Object o = Bencode.decode(file);
        if (!(o instanceof Map<?, ?> m) || !(m.get("info") instanceof Map<?, ?> info)) throw new IOException("not a torrent file");
        String hash = TorrentInfo.sha1Hex(Bencode.encode(info));
        String name = Bencode.str(info.get("name"));
        if (name == null || name.isBlank()) name = hash;
        List<String> trackers = new ArrayList<>();
        if (Bencode.str(m.get("announce")) != null) trackers.add(Bencode.str(m.get("announce")));
        if (m.get("announce-list") instanceof List<?> tiers) {
            for (Object t : tiers) if (t instanceof List<?> tier) for (Object u : tier) if (Bencode.str(u) != null && !trackers.contains(Bencode.str(u))) trackers.add(Bencode.str(u));
        }
        StringBuilder mg = new StringBuilder("magnet:?xt=urn:btih:").append(hash).append("&dn=").append(URLEncoder.encode(name, StandardCharsets.UTF_8));
        for (String t : trackers) mg.append("&tr=").append(URLEncoder.encode(t, StandardCharsets.UTF_8));
        return SearchResult.of(name, hash, mg.toString(), null, -1, -1, 0, "direct");
    }
}
