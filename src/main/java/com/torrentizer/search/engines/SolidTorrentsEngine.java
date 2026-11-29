package com.torrentizer.search.engines;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;
import com.torrentizer.util.Sizes;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.List;

/**
 * HTML search page (the site is now Bitsearch; the old JSON API is gone). Each result is a
 * {@code .torrent-result-card}: title link in h3, size in the span after the download icon, seeders/leechers in
 * the green/red stat spans, and the magnet link directly in the card.
 */
public class SolidTorrentsEngine extends BaseEngine {
    public SolidTorrentsEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "SolidTorrents"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return parse(fetch(baseUrl + "/search?q=" + enc(q) + "&sort=seeders&sort=desc&page=1"));
    }

    public List<SearchResult> parse(String html) {
        List<SearchResult> out = new ArrayList<>();
        for (Element card : Jsoup.parse(html).select(".torrent-result-card")) {
            Element magnetLink = card.selectFirst("a[href^=magnet:]");
            if (magnetLink == null) continue;
            String magnet = magnetLink.attr("href");
            String hash = InfoHash.fromMagnet(magnet);
            if (hash == null) continue;
            Element title = card.selectFirst("h3 a");
            String name = title == null ? hash : title.text().trim();
            Element sizeSpan = card.selectFirst(".torrent-result-meta i.fa-download + span");
            Element seeds = card.selectFirst(".text-green-600 .font-medium");
            Element leech = card.selectFirst(".text-red-600 .font-medium");
            out.add(SearchResult.of(name, hash, magnet, null,
                    seeds == null ? 0 : count(seeds.text()), leech == null ? 0 : count(leech.text()),
                    sizeSpan == null ? 0 : Sizes.parse(sizeSpan.text()), getName()));
        }
        return out;
    }
}
