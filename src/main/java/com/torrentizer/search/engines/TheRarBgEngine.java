package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.List;

/**
 * Ported from the qBittorrent plugin therarbg.py (BurningMop). Rows are {@code tr.list-entry}; cells have classes
 * n (name link to the detail page), s (size), se (seeders), le (leechers). The magnet is on the detail page.
 */
public class TheRarBgEngine extends BaseEngine {
    public TheRarBgEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "TheRarBg"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return resolve(parseRows(fetch(baseUrl + "/get-posts/order:-se:keywords:" + encPath(q.trim()) + "/?page=1")));
    }

    public List<Row> parseRows(String html) {
        List<Row> rows = new ArrayList<>();
        for (Element tr : Jsoup.parse(html).select("tr.list-entry")) {
            Element link = tr.selectFirst("td.n a[href]");
            if (link == null) continue;
            String href = link.attr("href");
            Element size = tr.selectFirst("td.s");
            Element seeds = tr.selectFirst("td.se");
            Element leech = tr.selectFirst("td.le");
            rows.add(new Row(link.text().trim(), href.startsWith("http") ? href : baseUrl + href, null, null,
                    seeds == null ? 0 : count(seeds.text()), leech == null ? 0 : count(leech.text()),
                    size == null ? 0 : Sizes.parse(size.text().replace(',', '.'))));
        }
        return rows;
    }
}
