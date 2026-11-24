package com.torrentizer.search;

import com.torrentizer.model.SearchResult;

import java.time.Duration;
import java.util.List;

public interface SearchEngine {
    String getName();

    Duration timeout();

    /** @param type requested kind (any|video|audio|software|ebook); engines may ignore it. */
    List<SearchResult> search(String query, String type) throws Exception;
}
