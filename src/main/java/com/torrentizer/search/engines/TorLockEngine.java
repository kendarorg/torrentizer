package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Ported from qBittorrent's torlock.py: results are inside {@code <article>}; each row has an
 * {@code a[href^=/torrent]} (skip rel=nofollow, those are ads) and cells with class ts (size), tul (seeds), tdl (leech).
 * The magnet is on the detail page.
 */
public class TorLockEngine extends BaseEngine {
    public TorLockEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "TorLock"; }

    @Override public Duration timeout() { return Duration.ofSeconds(60); }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        String path = encPath(q.trim().replaceAll("\\s+", "-"));
        return resolve(parseRows(fetch(baseUrl + "/all/torrents/" + path + ".html?sort=seeds&page=1")));
    }

    public List<Row> parseRows(String html) {
        List<Row> rows = new ArrayList<>();
        for (Element tr : Jsoup.parse(html).select("article tr")) {
            Element link = tr.selectFirst("a[href^=/torrent]");
            if (link == null || "nofollow".equalsIgnoreCase(link.attr("rel"))) continue;
            String href = link.attr("href");
            String[] parts = href.split("/");
            String torrentUrl = parts.length > 2 ? baseUrl + "/tor/" + parts[2] + ".torrent" : null;
            Element size = tr.selectFirst("td.ts");
            Element seeds = tr.selectFirst("td.tul");
            Element leech = tr.selectFirst("td.tdl");
            rows.add(new Row(link.text().trim(), baseUrl + href, torrentUrl, null,
                    seeds == null ? 0 : count(seeds.text()), leech == null ? 0 : count(leech.text()),
                    size == null ? 0 : Sizes.parse(size.text())));
        }
        return rows;
    }
}
