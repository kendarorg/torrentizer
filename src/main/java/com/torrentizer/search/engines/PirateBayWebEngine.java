package com.torrentizer.search.engines;

import com.fasterxml.jackson.databind.JsonNode;
import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scrapes the thepiratebay.org web search page ({@code /search.php?q=..&all=on&search=Pirate+Search&page=0&orderby=}).
 * Result rows are {@code li.list-entry}: name link to {@code /description.php?id=N}, magnet icon, size, seeds, leech.
 * The real site renders those rows with JavaScript (main.js fetching apibay), so the static page has none; in that case the
 * API server named in the page's own main.js ({@code var server='...'}) is queried instead. Rows without a magnet in the
 * row itself follow the detail link and read the magnet there.
 */
public class PirateBayWebEngine extends BaseEngine {
    private static final Pattern SERVER = Pattern.compile("var\\s+server\\s*=\\s*['\"]([^'\"]+)['\"]");
    static final String DEFAULT_API = "https://apibay.org";

    public PirateBayWebEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "PirateBayWeb"; }

    @Override public Duration timeout() { return Duration.ofSeconds(30); }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        String html = fetch(baseUrl + "/search.php?q=" + enc(q) + "&all=on&search=Pirate+Search&page=0&orderby=");
        List<Row> rows = parseRows(html);
        if (rows.isEmpty()) rows = apiRows(q, html);
        return resolve(rows);
    }

    /** Parses server-rendered result rows. */
    public List<Row> parseRows(String html) {
        List<Row> rows = new ArrayList<>();
        for (Element li : Jsoup.parse(html).select("li.list-entry")) {
            Element link = li.selectFirst("span.item-name a[href]");
            if (link == null) continue;
            String href = link.attr("href");
            String detail = href.startsWith("http") ? href : baseUrl + (href.startsWith("/") ? "" : "/") + href;
            Element magnet = li.selectFirst("a[href^=magnet:]");
            String hash = magnet == null ? null : InfoHash.fromMagnet(magnet.attr("href").replace("&amp;", "&"));
            Element sizeInput = li.selectFirst("span.item-size input[name=size]");
            long size = 0;
            if (sizeInput != null) {
                try { size = Long.parseLong(sizeInput.attr("value").trim()); } catch (NumberFormatException ignored) { }
            }
            if (size == 0) {
                Element sz = li.selectFirst("span.item-size");
                if (sz != null) size = Sizes.parse(sz.text());
            }
            rows.add(new Row(link.text().trim(), detail, null, hash, textCount(li, "span.item-seed"),
                    textCount(li, "span.item-leech"), size));
        }
        return rows;
    }

    private static int textCount(Element li, String css) {
        Element e = li.selectFirst(css);
        return e == null ? 0 : count(e.text());
    }

    /** JS-rendered page: ask the API server the page's main.js talks to, like the browser would. */
    private List<Row> apiRows(String q, String html) throws Exception {
        String api = DEFAULT_API;
        Element script = Jsoup.parse(html).selectFirst("script[src$=main.js]");
        if (script != null) {
            String src = script.attr("src");
            String js = fetch(src.startsWith("http") ? src : baseUrl + (src.startsWith("/") ? "" : "/") + src);
            Matcher m = SERVER.matcher(js);
            if (m.find()) api = m.group(1);
        }
        return parseApi(fetch(api.replaceAll("/+$", "") + "/q.php?q=" + enc(q)));
    }

    public List<Row> parseApi(String json) throws Exception {
        List<Row> rows = new ArrayList<>();
        for (JsonNode n : JSON.readTree(json)) {
            String hash = InfoHash.normalize(n.path("info_hash").asText());
            if (hash == null || InfoHash.isEmpty(hash)) continue; // "No results returned" placeholder
            rows.add(new Row(n.path("name").asText(), baseUrl + "/description.php?id=" + n.path("id").asText(), null,
                    hash, intOf(n.get("seeders")), intOf(n.get("leechers")), longOf(n.get("size"))));
        }
        return rows;
    }
}
