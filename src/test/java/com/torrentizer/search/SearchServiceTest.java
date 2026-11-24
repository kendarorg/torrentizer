package com.torrentizer.search;

import com.torrentizer.model.SearchResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SearchServiceTest {
    static String h(int i) { return String.format("%040x", i); }

    static SearchEngine fake(List<SearchResult> rs, String[] seenQuery) {
        return new SearchEngine() {
            public String getName() { return "fake"; }
            public Duration timeout() { return Duration.ofSeconds(5); }
            public List<SearchResult> search(String q, String type) { seenQuery[0] = q; return rs; }
        };
    }

    static SearchResult r(String name, int hash, long size, String category) {
        return new SearchResult(name, h(hash), "magnet:?xt=urn:btih:" + h(hash) + "&tr=udp%3A%2F%2Ft%3A1%2Fa", null, 0, 0, size,
                "fake", -1, "unknown", null, List.of("udp://t:1/a"), category);
    }

    @Test void quotedPhrasesFilterAndQuotesAreStrippedFromQuery() throws Exception {
        String[] seen = new String[1];
        var svc = new SearchService(List.of(fake(List.of(
                r("Big Buck Bunny 1080p", 1, 0, null), r("Big Bunny Buck", 2, 0, null)), seen)), null, new IndexerStats());
        var res = svc.search(new SearchService.Request("\"buck bunny\" 1080p", List.of(), null, null));
        assertEquals("buck bunny 1080p", seen[0]);
        assertEquals(1, res.results().size());
        assertEquals(1, res.filtered().quoted());
        assertEquals(List.of("udp://t:1/a"), res.results().get(0).trackers());
    }

    @Test void fileTypeAndSizeFilters() throws Exception {
        var svc = new SearchService(List.of(fake(List.of(
                r("a movie", 1, 2L << 30, "Movies"),
                r("an album", 2, 100L << 20, "Audio"),
                r("tiny movie", 3, 10L << 20, "Movies"),
                r("movie.mkv", 4, 0, null)), new String[1])), null, new IndexerStats());
        var res = svc.search(new SearchService.Request("x", List.of("video"),
                new SearchService.Size(50, "MB"), new SearchService.Size(3, "GB")));
        assertEquals(1, res.filtered().fileType());
        assertEquals(1, res.filtered().size());
        assertEquals(2, res.results().size()); // a movie + movie.mkv (unknown size kept)
    }

    @Test void mergesDuplicatesAndKeepsZeroSeeds() throws Exception {
        var svc = new SearchService(List.of(fake(List.of(r("a", 1, 5, null), r("a", 1, 5, null)), new String[1])), null, null);
        assertEquals(1, svc.search(new SearchService.Request("a", null, null, null)).results().size());
    }
}
