package com.torrentizer.search;

import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;
import com.torrentizer.util.Kinds;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class SearchAggregator {
    public static final int TOP = 10;
    private final List<SearchEngine> engines;
    private final int top;

    private String wantedType = "any";
    private long minSize = 0; // the app sets its own default (50 MB)
    private String query = "";

    /** @param type any|video|audio|software|ebook; @param minBytes results known to be smaller are dropped. */
    public SearchAggregator filters(String type, long minBytes) {
        this.wantedType = type == null ? "any" : type;
        this.minSize = Math.max(0, minBytes);
        return this;
    }

    public SearchAggregator(List<SearchEngine> engines) {
        this(engines, TOP);
    }

    public SearchAggregator(List<SearchEngine> engines, int top) {
        this.engines = engines;
        this.top = Math.max(1, top);
    }

    /** Words inside double quotes: every one must appear in a result's title (filtered locally). */
    static List<String> quotedWords(String raw) {
        List<String> req = new ArrayList<>();
        var m = java.util.regex.Pattern.compile("\"([^\"]*)\"").matcher(raw);
        while (m.find())
            for (String w : m.group(1).toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (!w.isEmpty()) req.add(w);
        return req;
    }

    /** The query sent to providers: all words, quotes removed. */
    static String unquoted(String raw) {
        return raw.replace("\"", " ").trim().replaceAll("\\s+", " ");
    }

    public List<SearchResult> search(String rawQuery) {
        try (SearchLog log = SearchLog.open(rawQuery)) {
            if (log != null) System.out.println("Log: " + log.file());
            List<SearchResult> res = searchInternal(rawQuery);
            if (log != null) {
                log.log("FINAL " + res.size() + " result(s) shown:");
                int i = 1;
                for (SearchResult r : res)
                    log.log(String.format("  %3d. seeds=%d leech=%d real=%d size=%d kind=%s src=%s hash=%s | %s%s", i++, r.seeders(),
                            r.leechers(), r.livePeers(), r.sizeBytes(), r.kind(), r.source(), r.infoHash(), r.name(),
                            r.warning() == null ? "" : " | WARN " + r.warning()));
            }
            return res;
        }
    }

    private List<SearchResult> searchInternal(String rawQuery) {
        final List<String> required = quotedWords(rawQuery);
        final String query = unquoted(rawQuery);
        List<SearchResult> all = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        try (var prog = com.torrentizer.util.Progress.start("Searching " + engines.size() + " engine(s)");
             ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<SearchEngine, Future<List<SearchResult>>> futures = new LinkedHashMap<>();
            SearchLog.note("QUERY \"" + query + "\" sent to " + engines.size() + " provider(s): "
                    + engines.stream().map(SearchEngine::getName).toList());
            for (SearchEngine e : engines) futures.put(e, ex.submit(() -> {
                long t = System.nanoTime();
                SearchLog.note("[" + e.getName() + "] search started");
                try {
                    List<SearchResult> got = e.search(query, wantedType);
                    SearchLog.note("[" + e.getName() + "] " + got.size() + " result(s) in " + (System.nanoTime() - t) / 1_000_000 + " ms");
                    for (SearchResult r : got)
                        SearchLog.note(String.format("    [%s] seeds=%d leech=%d size=%d hash=%s | %s", e.getName(), r.seeders(),
                                r.leechers(), r.sizeBytes(), r.infoHash(), r.name()));
                    return got;
                } catch (Exception ex2) {
                    SearchLog.note("[" + e.getName() + "] FAILED after " + (System.nanoTime() - t) / 1_000_000 + " ms: " + ex2);
                    throw ex2;
                }
            }));
            for (var entry : futures.entrySet()) {
                SearchEngine e = entry.getKey();
                try {
                    var got = entry.getValue().get(e.timeout().toMillis(), TimeUnit.MILLISECONDS);
                    counts.put(e.getName(), got.size());
                    all.addAll(got);
                } catch (Exception err) {
                    entry.getValue().cancel(true);
                    System.err.println("[" + e.getName() + "] failed: " + err.getClass().getSimpleName()
                            + (err.getMessage() == null ? "" : ": " + err.getMessage()));
                }
            }
        }
        this.query = query;
        if (!required.isEmpty()) {
            int before = all.size();
            all.removeIf(r -> {
                String n = r.name() == null ? "" : r.name().toLowerCase(Locale.ROOT);
                return !required.stream().allMatch(n::contains);
            });
            System.out.println("Quoted filter " + required + ": dropped " + (before - all.size()) + " title(s)");
        }
        SearchLog.note("COLLECTED " + all.size() + " raw result(s) from providers " + counts);
        int before = all.size();
        all = capPerProvider(all);
        SearchLog.note("CAP " + PER_PROVIDER + " per provider: " + before + " -> " + all.size());
        List<SearchResult> merged = merge(all, Integer.MAX_VALUE); // verify everything, cut to top N afterwards
        System.out.println("Engines returned: " + counts + (counts.size() < engines.size() ? " (" + (engines.size() - counts.size())
                + " failed/timed out)" : "") + "; " + all.size() + " raw -> " + merged.size() + " unique with seeds");
        List<SearchResult> out = annotate(merged, Map.of());
        return out.size() > top ? new ArrayList<>(out.subList(0, top)) : out;
    }

    /** Max results kept per provider (each Jackett indexer counts as its own provider), best seeders first. */
    static final int PER_PROVIDER = 50;

    private static List<SearchResult> capPerProvider(List<SearchResult> all) {
        Map<String, Integer> kept = new HashMap<>();
        List<SearchResult> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingInt(SearchResult::seeders).reversed());
        List<SearchResult> out = new ArrayList<>();
        for (SearchResult r : sorted) if (kept.merge(String.valueOf(r.source()), 1, Integer::sum) <= PER_PROVIDER) out.add(r);
        return out;
    }

    /** Sets kind and warning on each result and drops those too small or of another type than requested. */
    private List<SearchResult> annotate(List<SearchResult> in, Map<SearchResult, List<String>> filesOf) {
        List<String> words = new ArrayList<>();
        for (String w : query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (w.length() > 1) words.add(w);
        List<SearchResult> out = new ArrayList<>();
        int small = 0, wrongType = 0;
        for (SearchResult r : in) {
            List<String> files = filesOf.getOrDefault(r, List.of());
            boolean known = !files.isEmpty();
            String kind = known ? Kinds.fromFiles(files) : Kinds.fromName(r.name());
            if (r.sizeBytes() > 0 && r.sizeBytes() < minSize) { small++; continue; }
            if (!"any".equals(wantedType) && !"unknown".equals(kind) && !wantedType.equals(kind)
                    && (known || !"other".equals(kind))) { wrongType++; continue; }
            List<String> warn = new ArrayList<>();
            String bad = known && !"software".equals(kind) ? Kinds.dangerous(files) : null;
            if (bad != null) warn.add("contains executable " + bad);
            String lname = r.name().toLowerCase(Locale.ROOT);
            if (!words.isEmpty() && !words.stream().allMatch(lname::contains)) warn.add("title does not match search");
            if (r.sizeBytes() <= 0 && minSize > 0) warn.add("size unknown");
            if (!"any".equals(wantedType) && !known) warn.add("type guessed from title");
            out.add(new SearchResult(r.name(), r.infoHash(), r.magnet(), r.torrentUrl(), r.seeders(), r.leechers(),
                    r.sizeBytes(), r.source(), r.livePeers(), kind, warn.isEmpty() ? null : String.join("; ", warn),
                    r.trackers(), r.category()));
        }
        if (small + wrongType > 0)
            System.out.println("Filtered out: " + small + " under " + (minSize >> 20) + " MB, " + wrongType + " not of type '" + wantedType + "'");
        return out;
    }

    /** Dedup by info-hash, drop seeders &lt; 1, sort by seeders desc, keep top 10. */
    public static List<SearchResult> merge(List<SearchResult> results) {
        return merge(results, TOP);
    }

    public static List<SearchResult> merge(List<SearchResult> results, int top) {
        Map<String, List<SearchResult>> groups = new LinkedHashMap<>();
        for (SearchResult r : results) {
            String hash = InfoHash.normalize(r.infoHash());
            if (hash == null) hash = InfoHash.fromMagnet(r.magnet());
            if (hash == null) continue;
            groups.computeIfAbsent(hash, k -> new ArrayList<>()).add(r);
        }
        List<SearchResult> merged = new ArrayList<>();
        for (var g : groups.entrySet()) {
            List<SearchResult> list = g.getValue();
            SearchResult best = list.stream().max(Comparator.comparingInt(SearchResult::seeders)).get();
            String magnet = best.magnet();
            String url = best.torrentUrl();
            long size = best.sizeBytes();
            int leech = best.leechers();
            Set<String> sources = new LinkedHashSet<>();
            for (SearchResult r : list) {
                if (isBlank(magnet)) magnet = r.magnet();
                if (isBlank(url)) url = r.torrentUrl();
                if (size <= 0) size = r.sizeBytes();
                sources.add(r.source());
            }
            if (best.seeders() < 1) continue;
            merged.add(combine(list, best, g.getKey(), magnet, url, size, leech, sources));
        }
        merged.sort(Comparator.comparingInt(SearchResult::seeders).reversed());
        return merged.size() > top ? new ArrayList<>(merged.subList(0, top)) : merged;
    }

    /** Builds the merged candidate: best entry's numbers, union of trackers and sources, first known category. */
    static SearchResult combine(List<SearchResult> list, SearchResult best, String hash, String magnet, String url,
                                long size, int leech, Set<String> sources) {
        Set<String> trackers = new LinkedHashSet<>();
        String category = null;
        for (SearchResult r : list) {
            trackers.addAll(r.trackers());
            if (category == null) category = r.category();
        }
        return new SearchResult(best.name(), hash, magnet, url, best.seeders(), leech, size, String.join(", ", sources),
                -1, "unknown", null, new ArrayList<>(trackers), category);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
