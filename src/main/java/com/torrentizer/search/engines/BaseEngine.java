package com.torrentizer.search.engines;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.torrentizer.search.SearchEngine;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;

import java.io.IOException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

public abstract class BaseEngine implements SearchEngine {
    protected static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    protected final String baseUrl;

    protected BaseEngine(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(60);
    }

    protected String fetch(String url) throws IOException, InterruptedException {
        return fetch(url, timeout());
    }

    protected String fetch(String url, java.time.Duration requestTimeout) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .header("User-Agent", "Mozilla/5.0 (compatible; torrentizer)")
                .GET().build();
        long t0 = System.nanoTime();
        com.torrentizer.search.SearchLog.note("[" + getName() + "] GET " + com.torrentizer.search.SearchLog.clean(url));
        HttpResponse<String> res;
        try { res = CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (IOException | InterruptedException | RuntimeException e) {
            com.torrentizer.search.SearchLog.note("[" + getName() + "] ERROR " + e + " after " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            throw e;
        }
        com.torrentizer.search.SearchLog.note("[" + getName() + "] HTTP " + res.statusCode() + ", " + res.body().length() + " chars in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        if (res.statusCode() >= 400) throw new IOException("HTTP " + res.statusCode() + " from " + url);
        return res.body();
    }

    protected String post(String url, String formBody) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout())
                .header("User-Agent", "Mozilla/5.0 (compatible; torrentizer)")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody)).build();
        long t0 = System.nanoTime();
        com.torrentizer.search.SearchLog.note("[" + getName() + "] POST " + com.torrentizer.search.SearchLog.clean(url));
        HttpResponse<String> res;
        try { res = CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (IOException | InterruptedException | RuntimeException e) {
            com.torrentizer.search.SearchLog.note("[" + getName() + "] ERROR " + e + " after " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            throw e;
        }
        com.torrentizer.search.SearchLog.note("[" + getName() + "] HTTP " + res.statusCode() + ", " + res.body().length() + " chars in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        if (res.statusCode() >= 400) throw new IOException("HTTP " + res.statusCode() + " from " + url);
        return res.body();
    }

    /** Query-string encoding ("a b" -> "a+b"). */
    public static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Path-segment encoding ("a b" -> "a%20b"). */
    public static String encPath(String s) {
        return enc(s).replace("+", "%20");
    }

    /** Public trackers (same list as qBittorrent's piratebay plugin) so magnets also work without DHT. */
    static final List<String> TRACKERS = List.of(
            "udp://tracker.internetwarriors.net:1337/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://p4p.arenabg.ch:1337/announce",
            "udp://tracker.openbittorrent.com:6969/announce",
            "udp://www.torrent.eu.org:451/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://retracker.lanta-net.ru:2710/announce",
            "udp://open.stealth.si:80/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce");

    public static String buildMagnet(String hash, String name) {
        StringBuilder sb = new StringBuilder("magnet:?xt=urn:btih:").append(hash)
                .append("&dn=").append(enc(name == null ? "" : name));
        for (String t : TRACKERS) sb.append("&tr=").append(enc(t));
        return sb.toString();
    }

    protected static int intOf(JsonNode n) {
        if (n == null || n.isNull()) return 0;
        if (n.isNumber()) return n.asInt();
        try { return Integer.parseInt(n.asText().trim()); } catch (NumberFormatException e) { return 0; }
    }

    protected static long longOf(JsonNode n) {
        if (n == null || n.isNull()) return 0;
        if (n.isNumber()) return n.asLong();
        try { return Long.parseLong(n.asText().trim()); } catch (NumberFormatException e) { return 0; }
    }

    /** A scraped result row; the hash is only known after reading the detail page (unless the row already has it). */
    public record Row(String name, String detailUrl, String torrentUrl, String hash,
                      int seeders, int leechers, long size) {}

    /** How many top rows get their detail page fetched to find the magnet. */
    protected static final int DETAIL_LIMIT = 5;

    private static final Pattern MAGNET = Pattern.compile("href\\s*=\\s*['\"].*?(magnet:[^'\"]+)['\"]", Pattern.CASE_INSENSITIVE);

    /** Same idea as qBittorrent's plugins: find the magnet link in a detail page. */
    public static String magnetFromHtml(String html) {
        Matcher m = MAGNET.matcher(html);
        if (!m.find()) return null;
        return URLDecoder.decode(m.group(1).replace("&amp;", "&"), StandardCharsets.UTF_8);
    }

    /** Parses a number like "1,247" or "12"; 0 if absent. */
    public static int count(String s) {
        if (s == null) return 0;
        String d = s.replaceAll("[^0-9]", "");
        return d.isEmpty() || d.length() > 9 ? 0 : Integer.parseInt(d);
    }

    /** Resolves the top rows (by seeders) to results, fetching detail pages in parallel where the hash is unknown. */
    protected List<SearchResult> resolve(List<Row> rows) {
        List<Row> top = rows.stream().sorted(Comparator.comparingInt(Row::seeders).reversed()).limit(DETAIL_LIMIT).toList();
        List<SearchResult> out = new ArrayList<>();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<SearchResult>> fs = new ArrayList<>();
            for (Row r : top) fs.add(ex.submit(() -> toResult(r)));
            for (Future<SearchResult> f : fs) {
                try {
                    SearchResult r = f.get();
                    if (r != null) out.add(r);
                } catch (Exception ignored) {
                    // one bad detail page should not drop the others
                }
            }
        }
        return out;
    }

    private SearchResult toResult(Row r) throws Exception {
        String hash = InfoHash.normalize(r.hash());
        String magnet = null;
        if (hash == null && r.detailUrl() != null) {
            magnet = magnetFromHtml(fetch(r.detailUrl()));
            hash = InfoHash.fromMagnet(magnet);
        }
        if (hash == null) return null;
        if (magnet == null) magnet = buildMagnet(hash, r.name());
        return SearchResult.of(r.name(), hash, magnet, r.torrentUrl(), r.seeders(), r.leechers(), r.size(), getName());
    }
}
