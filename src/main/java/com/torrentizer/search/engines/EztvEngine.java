package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.List;

/**
 * Ported from qBittorrent's official eztv.py: POST {@code layout=def_wlinks} to /search/{query-with-hyphens};
 * rows are {@code tr[name=hover].forum_header_border} with the magnet in {@code a.magnet} and the title in
 * {@code a.epinfo}. Size is the cell ending in KB/MB/GB, seeders the last numeric cell. TV only; no leecher count.
 */
public class EztvEngine extends BaseEngine {
    public EztvEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "EZTV"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return parse(post(baseUrl + "/search/" + encPath(q.trim().replaceAll("\\s+", "-")), "layout=def_wlinks"));
    }

    public List<SearchResult> parse(String html) {
        List<SearchResult> out = new ArrayList<>();
        for (Element tr : Jsoup.parse(html).select("tr.forum_header_border[name=hover]")) {
            Element magnetLink = tr.selectFirst("a.magnet[href]");
            Element info = tr.selectFirst("a.epinfo");
            if (magnetLink == null || info == null) continue;
            String magnet = magnetLink.attr("href");
            String hash = InfoHash.fromMagnet(magnet);
            if (hash == null) continue;
            long size = 0;
            int seeds = 0;
            for (Element td : tr.select("td")) {
                String t = td.text().replace(",", "").trim();
                if (t.matches("(?i).*\\s(KB|MB|GB)$")) size = Sizes.parse(t);
                else if (t.matches("\\d+")) seeds = Integer.parseInt(t);
            }
            String name = info.attr("title").split(" \\(")[0].trim();
            if (name.isEmpty()) name = info.text().trim();
            out.add(SearchResult.of(name, hash, magnet, null, seeds, 0, size, getName()));
        }
        return out;
    }
}
