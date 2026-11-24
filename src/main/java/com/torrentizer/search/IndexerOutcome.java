package com.torrentizer.search;

/** What one indexer did during one search. */
public record IndexerOutcome(String name, boolean ok, long ms, int count, String error) {}
