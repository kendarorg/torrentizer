package com.torrentizer.model;

import java.util.List;

/**
 * The application's candidate format. seeders/leechers: counts claimed by the indexer (-1 = unknown), never verified here.
 * livePeers: reserved for the probe engine (-1 = not probed). kind: video|audio|software|ebook|iso|other|unknown.
 * warning: null or a short text. trackers: tracker URLs from the magnet. category: the indexer's category text or null.
 */
public record SearchResult(String name, String infoHash, String magnet, String torrentUrl,
                           int seeders, int leechers, long sizeBytes, String source, int livePeers,
                           String kind, String warning, List<String> trackers, String category) {
    public SearchResult {
        trackers = trackers == null ? List.of() : List.copyOf(trackers);
    }

    /** A fresh indexer result: not probed, kind unknown, trackers read from the magnet. */
    public static SearchResult of(String name, String infoHash, String magnet, String torrentUrl,
                                  int seeders, int leechers, long sizeBytes, String source) {
        return new SearchResult(name, infoHash, magnet, torrentUrl, seeders, leechers, sizeBytes, source, -1, "unknown", null,
                com.torrentizer.util.InfoHash.trackersFromMagnet(magnet), null);
    }
}
