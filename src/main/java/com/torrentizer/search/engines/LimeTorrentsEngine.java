package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ported from qBittorrent's limetorrents.py: result rows are {@code tr[bgcolor=#F4F4F4|#FFFFFF]} inside
 * {@code table.table2}; columns by position are name, date, size, seeds, leech. The magnet is on the detail page.
 */
public class LimeTorrentsEngine extends BaseEngine {
    private static final Pattern HASH = Pattern.compile("(?<![0-9a-fA-F])[0-9a-fA-F]{40}(?![0-9a-fA-F])");

    public LimeTorrentsEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "LimeTorrents"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        String path = encPath(q.trim().replaceAll("\\s+", "-"));
        return resolve(parseRows(fetch(baseUrl + "/search/all/" + path + "/seeds/1/")));
    }

    public List<Row> parseRows(String html) {
        List<Row> rows = new ArrayList<>();
        for (Element tr : Jsoup.parse(html).select("table.table2 tr")) {
            String bg = tr.attr("bgcolor");
            if (!bg.equalsIgnoreCase("#F4F4F4") && !bg.equalsIgnoreCase("#FFFFFF")) continue;
            Elements tds = tr.select("> td");
            if (tds.size() < 5) continue;
            Element link = tds.get(0).selectFirst("a[href$=.html]");
            if (link == null) continue;
            String href = link.attr("href");
            String detail = href.startsWith("http") ? href : baseUrl + href;
            Matcher m = HASH.matcher(tds.get(0).html()); // some rows link itorrents.org/torrent/<hash>.torrent
            rows.add(new Row(link.text().trim(), detail, null, m.find() ? m.group() : null,
                    count(tds.get(3).text()), count(tds.get(4).text()), Sizes.parse(tds.get(2).text())));
        }
        return rows;
    }
}
