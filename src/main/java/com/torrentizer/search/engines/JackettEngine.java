package com.torrentizer.search.engines;

import com.fasterxml.jackson.databind.JsonNode;
import com.torrentizer.jackett.JackettManager;
import com.torrentizer.model.SearchResult;
import com.torrentizer.util.InfoHash;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class JackettEngine extends BaseEngine {
    private final CompletableFuture<Optional<JackettManager.Info>> info;

    public JackettEngine(CompletableFuture<Optional<JackettManager.Info>> info) {
        super("http://localhost:9117");
        this.info = info;
    }

    @Override public String getName() { return "Jackett"; }

    @Override public Duration timeout() { return Duration.ofSeconds(60); }

    /** Per-indexer limit: one slow indexer must not take the others down with it. */
    static final Duration INDEXER_TIMEOUT = Duration.ofSeconds(30);

    private volatile com.torrentizer.search.IndexerBlacklist blacklist = new com.torrentizer.search.IndexerBlacklist();

    public void setBlacklist(com.torrentizer.search.IndexerBlacklist b) { this.blacklist = b; }

    /** Indexer list of the last successful fetch; used when Jackett can't be asked. */
    private volatile List<JackettManager.Idx> lastKnown = List.of();

    /** Result of one search over all indexers. */
    public record Outcome(List<SearchResult> results, List<com.torrentizer.search.IndexerOutcome> indexers, List<String> warnings) {}

    @Override
    public List<SearchResult> search(String q, String type) throws Exception {
        return searchDetailed(q).results();
    }

    /**
     * Fetches the current indexer list from Jackett (falling back to the last known one, with a warning), then queries
     * every configured indexer in parallel, each with its own timeout. Slow or failing indexers are reported and skipped.
     */
    public Outcome searchDetailed(String q) throws Exception {
        List<String> warnings = new ArrayList<>();
        Optional<JackettManager.Info> i;
        try { i = info.get(25, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException e) {
            return new Outcome(List.of(), List.of(), List.of("Jackett is still starting (the first start downloads it); try again shortly"));
        }
        if (i.isEmpty()) return new Outcome(List.of(), List.of(), List.of("Jackett is not available"));
        List<JackettManager.Idx> idx;
        try {
            idx = JackettManager.listIndexers(i.get()).stream().filter(JackettManager.Idx::configured).toList();
            lastKnown = idx;
        } catch (Exception e) {
            idx = lastKnown;
            warnings.add("Could not fetch the indexer list from Jackett (" + e.getMessage() + "); using the last known list of "
                    + idx.size() + " indexer(s)");
        }
        idx = idx.stream().filter(x -> !blacklist.contains(x.name())).toList();
        String base = i.get().baseUrl() + "/api/v2.0/indexers/";
        String tail = "/results?apikey=" + enc(i.get().apiKey()) + "&Query=" + enc(q);
        com.torrentizer.search.SearchLog.note("[Jackett] querying " + idx.size() + " configured indexer(s) separately, "
                + INDEXER_TIMEOUT.toSeconds() + " s each");
        List<SearchResult> out = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<com.torrentizer.search.IndexerOutcome> outcomes = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var ex = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (var x : idx) fs.add(ex.submit(() -> {
                long t = System.nanoTime();
                try {
                    List<SearchResult> got = parse(fetch(base + enc(x.id()) + tail, INDEXER_TIMEOUT));
                    long ms = (System.nanoTime() - t) / 1_000_000;
                    com.torrentizer.search.SearchLog.note("[Jackett:" + x.name() + "] " + got.size() + " result(s) in " + ms + " ms");
                    out.addAll(got);
                    outcomes.add(new com.torrentizer.search.IndexerOutcome(x.name(), true, ms, got.size(), null));
                } catch (Exception e) {
                    long ms = (System.nanoTime() - t) / 1_000_000;
                    com.torrentizer.search.SearchLog.note("[Jackett:" + x.name() + "] skipped after " + ms + " ms: " + e);
                    outcomes.add(new com.torrentizer.search.IndexerOutcome(x.name(), false, ms, 0,
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
                return null;
            }));
            long deadline = System.nanoTime() + INDEXER_TIMEOUT.toNanos() + 5_000_000_000L;
            for (var f : fs) {
                try { f.get(Math.max(1, (deadline - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS); }
                catch (Exception e) { f.cancel(true); }
            }
        }
        List<com.torrentizer.search.IndexerOutcome> sorted = new ArrayList<>(outcomes);
        for (var x : idx) if (sorted.stream().noneMatch(o -> o.name().equals(x.name())))
            sorted.add(new com.torrentizer.search.IndexerOutcome(x.name(), false, INDEXER_TIMEOUT.toMillis(), 0, "timed out"));
        return new Outcome(new ArrayList<>(out), sorted, warnings);
    }

    /** Adds the public indexers Jackett knows but has not configured yet. Returns a message for the UI. */
    public String reloadIndexers() throws Exception {
        Optional<JackettManager.Info> i;
        try { i = info.get(25, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException e) { throw new IllegalStateException("Jackett is still starting; try again shortly"); }
        if (i.isEmpty()) throw new IllegalStateException("Jackett is not available");
        int[] r = JackettManager.addPublicIndexers(i.get().baseUrl(), i.get().apiKey());
        return r[1] == 0 ? "No new public indexers to add" : "Added " + r[0] + " of " + r[1] + " new public indexer(s)";
    }

    /** Indexers known to report invented seeder counts (lowercase names). */
    static final java.util.Set<String> SPAM_INDEXERS = java.util.Set.of("filemood");

    public List<SearchResult> parse(String json) throws Exception {
        List<SearchResult> out = new ArrayList<>();
        for (JsonNode n : JSON.readTree(json).path("Results")) {
            String magnet = n.path("MagnetUri").asText(null);
            String hash = InfoHash.normalize(n.path("InfoHash").asText(null));
            if (hash == null) hash = InfoHash.fromMagnet(magnet);
            if (hash == null) continue;
            String tracker = n.path("Tracker").asText("");
            if (SPAM_INDEXERS.contains(tracker.toLowerCase())) continue; // fake seeder counts crowd out real results
            String name = n.path("Title").asText();
            if (magnet == null || magnet.isEmpty()) magnet = buildMagnet(hash, name);
            int seeders = intOf(n.get("Seeders"));
            int peers = intOf(n.get("Peers"));
            out.add(new SearchResult(name, hash, magnet, n.path("Link").asText(null), seeders,
                    Math.max(0, peers - seeders), longOf(n.get("Size")),
                    n.hasNonNull("Tracker") ? n.get("Tracker").asText() : "Jackett", -1, "unknown", null,
                    InfoHash.trackersFromMagnet(magnet), n.hasNonNull("CategoryDesc") ? n.get("CategoryDesc").asText() : null));
        }
        return out;
    }
}
