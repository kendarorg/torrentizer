package com.torrentizer.search;

import com.torrentizer.model.SearchResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SearchAggregatorTest {
    static String h(int i) { return String.format("%040x", i); }

    static SearchResult r(String name, int hash, int seeds, String magnet, String src) {
        return SearchResult.of(name, h(hash), magnet, null, seeds, 1, 100, src);
    }

    @Test void dedupKeepsBestSeedersAndMergesSources() {
        var out = SearchAggregator.merge(List.of(
                r("A", 1, 5, "magnet:a", "X"),
                r("A", 1, 50, null, "Y")));
        assertEquals(1, out.size());
        assertEquals(50, out.get(0).seeders());
        assertEquals("magnet:a", out.get(0).magnet()); // filled from the other entry
        assertEquals("X, Y", out.get(0).source());
    }

    @Test void dedupIsCaseInsensitiveAndUsesMagnetWhenHashMissing() {
        var upper = SearchResult.of("A", h(255).toUpperCase(), "m", null, 3, 0, 1, "X");
        var viaMagnet = SearchResult.of("A", null, "magnet:?xt=urn:btih:" + h(255), null, 4, 0, 1, "Y");
        assertEquals(1, SearchAggregator.merge(List.of(upper, viaMagnet)).size());
    }

    @Test void dropsZeroSeedersAndUnresolvableHashes() {
        var out = SearchAggregator.merge(List.of(
                r("dead", 1, 0, "m", "X"),
                SearchResult.of("nohash", null, null, null, 9, 0, 1, "X"),
                r("ok", 2, 1, "m", "X")));
        assertEquals(1, out.size());
        assertEquals("ok", out.get(0).name());
    }

    @Test void sortsDescendingAndKeepsTop10() {
        List<SearchResult> in = new ArrayList<>();
        for (int i = 1; i <= 15; i++) in.add(r("n" + i, i, i, "m", "X"));
        var out = SearchAggregator.merge(in);
        assertEquals(10, out.size());
        assertEquals(15, out.get(0).seeders());
        assertEquals(6, out.get(9).seeders());
    }

    @Test void failingEngineDoesNotAbortOthers() {
        SearchEngine bad = new SearchEngine() {
            public String getName() { return "bad"; }
            public Duration timeout() { return Duration.ofSeconds(1); }
            public List<SearchResult> search(String q, String type) { throw new RuntimeException("boom"); }
        };
        SearchEngine good = new SearchEngine() {
            public String getName() { return "good"; }
            public Duration timeout() { return Duration.ofSeconds(1); }
            public List<SearchResult> search(String q, String type) { return List.of(r("ok", 1, 5, "m", "good")); }
        };
        var out = new SearchAggregator(List.of(bad, good)).search("q");
        assertEquals(1, out.size());
    }

    @Test void slowEngineIsCutOffAtItsTimeout() {
        SearchEngine slow = new SearchEngine() {
            public String getName() { return "slow"; }
            public Duration timeout() { return Duration.ofMillis(200); }
            public List<SearchResult> search(String q, String type) throws Exception { Thread.sleep(5000); return List.of(r("x", 1, 5, "m", "slow")); }
        };
        long t = System.currentTimeMillis();
        var out = new SearchAggregator(List.of(slow)).search("q");
        assertTrue(out.isEmpty());
        assertTrue(System.currentTimeMillis() - t < 3000);
    }
}
