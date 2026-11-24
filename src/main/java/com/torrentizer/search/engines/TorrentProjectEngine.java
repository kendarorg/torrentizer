package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.List;

/**
 * Ported from qBittorrent's torrentproject.py: results are the child divs of {@code #similarfiles}; inside each,
 * spans by position are 0 name (with link), 1 torrent link, 2 seeds, 3 leech, 4 date, 5 size
 * (spans titled "verified" are not counted). The magnet is on the detail page.
 */
public class TorrentProjectEngine extends BaseEngine {
    public TorrentProjectEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "TorrentProject"; }

    @Override
    public List<SearchResult> search(String q, String type) {
        try {
            return resolve(parseRows(fetch(baseUrl + "/browse?t=" + enc(q.trim()) + "&p=0")));
        } catch (Exception e) {
            return List.of(); // mirror is flaky: fail silently
        }
    }

    public List<Row> parseRows(String html) {
        Document doc = Jsoup.parse(html);
        List<Row> rows = new ArrayList<>();
        Element results = doc.getElementById("similarfiles");
        if (results == null) return rows;
        for (Element div : results.children()) {
            if (!div.tagName().equals("div") || div.className().contains("gac_bb")) continue;
            List<Element> spans = div.select("span").stream().filter(s -> !"verified".equals(s.attr("title"))).toList();
            if (spans.size() < 6) continue;
            Element nameLink = spans.get(0).selectFirst("a[href]");
            if (nameLink == null) continue;
            String name = spans.get(0).text().trim();
            if (name.isEmpty() || name.equalsIgnoreCase("nome")) continue;
            Element torrLink = spans.get(1).selectFirst("a[href]");
            rows.add(new Row(name, baseUrl + nameLink.attr("href"),
                    torrLink == null ? null : baseUrl + torrLink.attr("href"), null,
                    count(spans.get(2).text()), count(spans.get(3).text()), Sizes.parse(spans.get(5).text())));
        }
        return rows;
    }
}
