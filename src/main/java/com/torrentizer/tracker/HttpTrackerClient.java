package com.torrentizer.tracker;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** HTTP(S) tracker: compact announce and multi-hash scrape (announce URL with the last "announce" replaced by "scrape"). */
public final class HttpTrackerClient implements TrackerClient {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private final String announceUrl;
    private final Duration timeout;

    public HttpTrackerClient(String announceUrl, Duration timeout) {
        this.announceUrl = announceUrl;
        this.timeout = timeout;
    }

    @Override
    public int maxScrapeBatch() { return 40; }

    @Override
    public Map<String, Swarm> scrape(List<String> hexHashes) throws IOException, InterruptedException {
        int i = announceUrl.lastIndexOf("/announce");
        if (i < 0) return null;
        StringBuilder url = new StringBuilder(announceUrl.substring(0, i)).append("/scrape").append(announceUrl.substring(i + 9));
        char sep = url.indexOf("?") >= 0 ? '&' : '?';
        for (String h : hexHashes) { url.append(sep).append("info_hash=").append(escape(HexFormat.of().parseHex(h))); sep = '&'; }
        HttpResponse<byte[]> resp = get(url.toString());
        if (resp.statusCode() == 404) return null;
        if (resp.statusCode() != 200) throw new IOException("HTTP " + resp.statusCode());
        if (!(Bencode.decode(resp.body()) instanceof Map<?, ?> m)) throw new IOException("bad scrape response");
        if (!(m.get("files") instanceof Map<?, ?> files)) return null; // failure reason or scrape unsupported
        Map<String, Swarm> out = new HashMap<>();
        for (var e : files.entrySet()) {
            if (!(e.getKey() instanceof String k) || k.length() != 20 || !(e.getValue() instanceof Map<?, ?> v)) continue;
            out.put(HexFormat.of().formatHex(k.getBytes(StandardCharsets.ISO_8859_1)),
                    new Swarm((int) Bencode.num(v.get("complete"), 0), (int) Bencode.num(v.get("incomplete"), 0)));
        }
        return out;
    }

    @Override
    public Announce announce(String hexHash) throws IOException, InterruptedException {
        String url = announceUrl + (announceUrl.contains("?") ? "&" : "?") + "info_hash=" + escape(HexFormat.of().parseHex(hexHash))
                + "&peer_id=" + escape(PEER_ID) + "&port=6881&uploaded=0&downloaded=0&left=1073741824&compact=1&numwant=50";
        HttpResponse<byte[]> resp = get(url);
        if (resp.statusCode() != 200) throw new IOException("HTTP " + resp.statusCode());
        if (!(Bencode.decode(resp.body()) instanceof Map<?, ?> m)) throw new IOException("bad announce response");
        if (m.get("failure reason") != null) throw new IOException("tracker: " + Bencode.str(m.get("failure reason")));
        List<InetSocketAddress> peers = new ArrayList<>();
        Object p = m.get("peers");
        if (p instanceof byte[] compact) {
            for (int i = 0; i + 6 <= compact.length; i += 6) {
                int port = ((compact[i + 4] & 0xff) << 8) | (compact[i + 5] & 0xff);
                if (port == 0) continue;
                try { peers.add(new InetSocketAddress(InetAddress.getByAddress(Arrays.copyOfRange(compact, i, i + 4)), port)); } catch (Exception ignored) {}
            }
        } else if (p instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> pm && Bencode.str(pm.get("ip")) != null) {
                    int port = (int) Bencode.num(pm.get("port"), 0);
                    if (port > 0) peers.add(InetSocketAddress.createUnresolved(Bencode.str(pm.get("ip")), port));
                }
            }
        }
        return new Announce((int) Bencode.num(m.get("interval"), 1800), (int) Bencode.num(m.get("min interval"), 0),
                (int) Bencode.num(m.get("complete"), 0), (int) Bencode.num(m.get("incomplete"), 0), peers);
    }

    private HttpResponse<byte[]> get(String url) throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    static String escape(byte[] b) {
        StringBuilder q = new StringBuilder();
        for (byte x : b) q.append('%').append(String.format("%02X", x & 0xff));
        return q.toString();
    }
}
