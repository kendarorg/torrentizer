package com.torrentizer.search;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Indexer names that are never searched. Names match case-insensitively; the display name is kept as first entered. */
public class IndexerBlacklist {
    private final Map<String, String> names = new ConcurrentHashMap<>();
    private volatile Consumer<List<String>> sink = l -> {};

    /** Called with the full list after every change (used to persist it). */
    public void onChange(Consumer<List<String>> sink) { this.sink = sink; }

    public void restore(Collection<String> list) {
        for (String n : list) {
            String t = n == null ? "" : n.trim();
            if (!t.isEmpty()) names.putIfAbsent(key(t), t);
        }
    }

    public boolean contains(String name) { return name != null && names.containsKey(key(name)); }

    /** Returns false when the name is blank or already listed. */
    public boolean add(String name) {
        String t = name == null ? "" : name.trim();
        if (t.isEmpty() || names.putIfAbsent(key(t), t) != null) return false;
        sink.accept(list());
        return true;
    }

    /** Returns false when the name was not listed. */
    public boolean remove(String name) {
        if (name == null || names.remove(key(name)) == null) return false;
        sink.accept(list());
        return true;
    }

    public List<String> list() {
        List<String> out = new ArrayList<>(names.values());
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    private static String key(String n) { return n.trim().toLowerCase(Locale.ROOT); }
}
