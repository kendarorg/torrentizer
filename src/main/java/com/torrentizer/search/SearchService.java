package com.torrentizer.search;

import com.torrentizer.model.SearchResult;
import com.torrentizer.search.engines.JackettEngine;
import com.torrentizer.util.InfoHash;
import com.torrentizer.util.Kinds;

import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Search pipeline: query every source with all terms (quotes stripped), merge by infohash, then apply the quoted-phrase,
 * file type and size filters. No network checks against trackers or peers.
 */
public class SearchService {
    public record Size(double value, String unit) {
        public long bytes() {
            return (long) (value * ("GB".equalsIgnoreCase(unit) ? 1L << 30 : 1L << 20));
        }
    }

    public record Request(String query, List<String> fileTypes, Size minSize, Size maxSize) {}

    public record Filtered(int quoted, int fileType, int size) {}

    public record Response(List<SearchResult> results, List<IndexerOutcome> indexers, Filtered filtered,
                           List<String> warnings, int total) {}

    private static final Pattern QUOTED = Pattern.compile("\"([^\"]*)\"");

    private final List<SearchEngine> others;
    private final JackettEngine jackett; // nullable
    private final IndexerStats stats;
    private volatile IndexerBlacklist blacklist = new IndexerBlacklist();

    public SearchService(List<SearchEngine> others, JackettEngine jackett, IndexerStats stats) {
        this.others = others;
        this.jackett = jackett;
        this.stats = stats;
    }

    public void setBlacklist(IndexerBlacklist b) {
        this.blacklist = b;
        if (jackett != null) jackett.setBlacklist(b);
    }

    /** Double-quoted phrases, trimmed and lower-cased; empty ones dropped. */
    public static List<String> phrases(String raw) {
        List<String> out = new ArrayList<>();
        Matcher m = QUOTED.matcher(raw);
        while (m.find()) {
            String p = m.group(1).trim().toLowerCase(Locale.ROOT);
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    /** The query sent to every source: all terms, quotes removed. */
    public static String stripQuotes(String raw) {
        return raw.replace("\"", " ").trim().replaceAll("\\s+", " ");
    }

    public Response search(Request req) throws Exception {
        String raw = req.query() == null ? "" : req.query();
        String q = stripQuotes(raw);
        if (q.isEmpty()) throw new IllegalArgumentException("query is empty");
        List<String> warnings = new CopyOnWriteArrayList<>();
        List<IndexerOutcome> outcomes = new CopyOnWriteArrayList<>();
        List<SearchResult> all = new CopyOnWriteArrayList<>();

        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> fs = new ArrayList<>();
            if (jackett != null) fs.add(ex.submit(() -> {
                try {
                    JackettEngine.Outcome o = jackett.searchDetailed(q);
                    all.addAll(o.results());
                    outcomes.addAll(o.indexers());
                    warnings.addAll(o.warnings());
                } catch (Exception e) {
                    warnings.add("Jackett search failed: " + e);
                }
                return null;
            }));
            for (SearchEngine e : others) {
                if (blacklist.contains(e.getName())) continue;
                Future<List<SearchResult>> f = ex.submit(() -> e.search(q, "any"));
                fs.add(ex.submit(() -> {
                    long t = System.nanoTime();
                    try {
                        List<SearchResult> got = f.get(e.timeout().toMillis(), TimeUnit.MILLISECONDS);
                        all.addAll(got);
                        outcomes.add(new IndexerOutcome(e.getName(), true, (System.nanoTime() - t) / 1_000_000, got.size(), null));
                    } catch (Exception err) {
                        f.cancel(true);
                        Throwable c = err instanceof ExecutionException && err.getCause() != null ? err.getCause() : err;
                        outcomes.add(new IndexerOutcome(e.getName(), false, (System.nanoTime() - t) / 1_000_000, 0,
                                c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage()));
                    }
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get();
        }
        List<IndexerOutcome> sorted = new ArrayList<>(outcomes);
        sorted.sort(Comparator.comparing(IndexerOutcome::name, String.CASE_INSENSITIVE_ORDER));
        if (stats != null) sorted.forEach(stats::record);

        List<SearchResult> merged = mergeAll(all);
        int total = merged.size();

        List<String> need = phrases(raw);
        int quoted = 0;
        if (!need.isEmpty()) {
            int before = merged.size();
            merged.removeIf(r -> {
                String n = r.name() == null ? "" : r.name().toLowerCase(Locale.ROOT);
                return !need.stream().allMatch(n::contains);
            });
            quoted = before - merged.size();
        }

        var groups = FileTypes.select(req.fileTypes());
        int fileType = 0;
        if (!groups.isEmpty()) {
            int before = merged.size();
            merged.removeIf(r -> !FileTypes.matchesAny(groups, r));
            fileType = before - merged.size();
        }

        int size = 0;
        long min = req.minSize() == null ? 0 : req.minSize().bytes();
        long max = req.maxSize() == null ? 0 : req.maxSize().bytes();
        if (min > 0 || max > 0) {
            int before = merged.size();
            // an unknown size (0) cannot be judged here; it is enforced against the real size once metadata arrives
            merged.removeIf(r -> r.sizeBytes() > 0 && ((min > 0 && r.sizeBytes() < min) || (max > 0 && r.sizeBytes() > max)));
            size = before - merged.size();
        }
        merged.sort(Comparator.comparingInt(SearchResult::seeders).reversed());
        List<SearchResult> out = new ArrayList<>();
        for (SearchResult r : merged) out.add(withKind(r));
        return new Response(out, sorted, new Filtered(quoted, fileType, size), new ArrayList<>(warnings), total);
    }

    private static SearchResult withKind(SearchResult r) {
        return new SearchResult(r.name(), r.infoHash(), r.magnet(), r.torrentUrl(), r.seeders(), r.leechers(), r.sizeBytes(),
                r.source(), -1, Kinds.fromName(r.name()), null, r.trackers(), r.category());
    }

    /** Merges results sharing an infohash (best seeders wins, trackers and sources are unioned). Keeps zero-seed entries. */
    public static List<SearchResult> mergeAll(List<SearchResult> results) {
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
            String magnet = best.magnet(), url = best.torrentUrl();
            long size = best.sizeBytes();
            Set<String> sources = new LinkedHashSet<>();
            for (SearchResult r : list) {
                if (magnet == null || magnet.isBlank()) magnet = r.magnet();
                if (url == null || url.isBlank()) url = r.torrentUrl();
                if (size <= 0) size = r.sizeBytes();
                sources.add(r.source());
            }
            merged.add(SearchAggregator.combine(list, best, g.getKey(), magnet, url, size, best.leechers(), sources));
        }
        return merged;
    }
}
