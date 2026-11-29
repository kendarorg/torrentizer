package com.torrentizer.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Running response time and failure counts per indexer, kept in memory. */
public class IndexerStats {
    public record Row(String name, long requests, long failures, long avgMs, String lastError) {}

    private static final class Acc {
        long requests, failures, totalMs;
        String lastError;
    }

    private final Map<String, Acc> map = new ConcurrentHashMap<>();
    private volatile java.util.function.Consumer<Row> sink = r -> {};

    /** Called with the updated row after every recorded outcome (used to persist the stats). */
    public void onChange(java.util.function.Consumer<Row> sink) { this.sink = sink; }

    /** Restores persisted rows at startup. */
    public void restore(List<Row> rows) {
        for (Row r : rows) {
            Acc a = new Acc();
            a.requests = r.requests(); a.failures = r.failures(); a.totalMs = r.avgMs() * r.requests(); a.lastError = r.lastError();
            map.put(r.name(), a);
        }
    }

    public void record(IndexerOutcome o) {
        Acc a = map.computeIfAbsent(o.name(), k -> new Acc());
        synchronized (a) {
            a.requests++;
            a.totalMs += o.ms();
            if (!o.ok()) {
                a.failures++;
                a.lastError = o.error();
            }
        }
        sink.accept(row(o.name(), a));
    }

    private static Row row(String name, Acc a) {
        synchronized (a) {
            return new Row(name, a.requests, a.failures, a.requests == 0 ? 0 : a.totalMs / a.requests, a.lastError);
        }
    }

    public List<Row> rows() {
        List<Row> out = new ArrayList<>();
        for (var e : map.entrySet()) {
            out.add(row(e.getKey(), e.getValue()));
        }
        out.sort(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }
}
