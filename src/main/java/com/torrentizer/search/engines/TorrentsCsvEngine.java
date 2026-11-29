package com.torrentizer.search.engines;

import com.fasterxml.jackson.databind.JsonNode;
import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;

import java.util.ArrayList;
import java.util.List;

public class TorrentsCsvEngine extends BaseEngine {
    public TorrentsCsvEngine(String baseUrl) { super(baseUrl); }

    @Override public String getName() { return "TorrentsCsv"; }

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return parse(fetch(baseUrl + "/service/search?q=" + enc(q)));
    }

    public List<SearchResult> parse(String json) throws Exception {
        JsonNode root = JSON.readTree(json);
        JsonNode list = root.isArray() ? root : root.path("torrents");
        List<SearchResult> out = new ArrayList<>();
        for (JsonNode n : list) {
            String hash = InfoHash.normalize(n.path("infohash").asText(null));
            if (hash == null) continue;
            String name = n.path("name").asText();
            out.add(SearchResult.of(name, hash, buildMagnet(hash, name), null,
                    intOf(n.get("seeders")), intOf(n.get("leechers")), longOf(n.get("size_bytes")), getName()));
        }
        return out;
    }
}
