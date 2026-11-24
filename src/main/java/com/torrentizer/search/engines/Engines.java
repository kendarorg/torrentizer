package com.torrentizer.search.engines;

import com.torrentizer.search.SearchEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/** The built-in (non-Jackett) search engines, used by the server. */
public final class Engines {
    private Engines() {}

    /** @param url base URL for an engine name and its default; @param enabled whether an engine name is enabled. */
    public static List<SearchEngine> builtin(BiFunction<String, String, String> url, Predicate<String> enabled) {
        List<SearchEngine> all = List.of(
                new PirateBayEngine(url.apply("PirateBay", "https://apibay.org")),
                new PirateBayWebEngine(url.apply("PirateBayWeb", "https://thepiratebay.org")),
                new SolidTorrentsEngine(url.apply("SolidTorrents", "https://solidtorrents.to")),
                new TorrentsCsvEngine(url.apply("TorrentsCsv", "https://torrents-csv.com")),
                new LimeTorrentsEngine(url.apply("LimeTorrents", "https://www.limetorrents.lol")),
                new TorLockEngine(url.apply("TorLock", "https://www.torlock.com")),
                new TorrentProjectEngine(url.apply("TorrentProject", "https://torrentproject.com.se")),
                new TheRarBgEngine(url.apply("TheRarBg", "https://therarbg.com")),
                new EztvEngine(url.apply("EZTV", "https://eztvx.to")));
        List<SearchEngine> out = new ArrayList<>();
        for (SearchEngine e : all) if (enabled.test(e.getName())) out.add(e);
        return out;
    }
}
