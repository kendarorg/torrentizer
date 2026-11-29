package com.torrentizer.search.engines;

import com.fasterxml.jackson.databind.JsonNode;
import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;

import java.util.ArrayList;
import java.util.List;

public class PirateBayEngine extends BaseEngine {
    public PirateBayEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "PirateBay"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return parse(fetch(baseUrl + "/q.php?all=on&q=" + enc(q)));
    }

    public List<SearchResult> parse(String json) throws Exception {
        List<SearchResult> out = new ArrayList<>();
        for (JsonNode n : JSON.readTree(json)) {
            String hash = InfoHash.normalize(n.path("info_hash").asText());
            if (hash == null || InfoHash.isEmpty(hash)) continue; // "No results returned" placeholder
            String name = n.path("name").asText();
            out.add(SearchResult.of(name, hash, buildMagnet(hash, name), null,
                    intOf(n.get("seeders")), intOf(n.get("leechers")), longOf(n.get("size")), getName()));
        }
        return out;
    }
}
