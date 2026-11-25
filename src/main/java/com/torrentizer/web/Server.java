package com.torrentizer.web;

import com.torrentizer.config.ServerConfig;
import com.torrentizer.dht.MlDhtClient;
import com.torrentizer.group.GroupManager;
import com.torrentizer.jackett.JackettManager;
import com.torrentizer.poll.PollManager;
import com.torrentizer.search.IndexerStats;
import com.torrentizer.search.SearchService;
import com.torrentizer.search.engines.Engines;
import com.torrentizer.search.engines.JackettEngine;
import com.torrentizer.storage.Db;
import com.torrentizer.storage.Store;

import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

/** Server mode entry point: wires storage, search, groups, polling and the web server. */
public final class Server {
    private Server() {}

    public static int run() throws Exception {
        ServerConfig cfg = ServerConfig.load();
        Db db = new Db(cfg.dataDir().resolve("torrentizer.db"), 3);
        Store store = new Store(db);
        IndexerStats stats = new IndexerStats();
        stats.restore(store.loadIndexers());
        stats.onChange(store::saveIndexer);
        JackettManager embedded = null;
        JackettEngine jackett;
        if (cfg.jackettEmbedded()) {
            embedded = new JackettManager(java.nio.file.Path.of(".localJackett").toAbsolutePath(), cfg.jackettPort());
            jackett = new JackettEngine(embedded.startAsync());
            System.err.println("No Jackett configured: running a portable Jackett in " + java.nio.file.Path.of(".localJackett").toAbsolutePath());
        } else if (!cfg.jackettApiKey().isEmpty()) {
            JackettManager.Info ext = new JackettManager.Info(cfg.jackettUrl(), cfg.jackettApiKey());
            JackettManager.autoAddPublicIndexers(ext);
            jackett = new JackettEngine(CompletableFuture.completedFuture(Optional.of(ext)));
        } else {
            jackett = new JackettEngine(CompletableFuture.supplyAsync(() -> {
                for (int i = 0; i < 120; i++) {
                    String k = JackettManager.readApiKey(cfg.jackettConfigDir());
                    if (k != null) {
                        JackettManager.Info ext = new JackettManager.Info(cfg.jackettUrl(), k);
                        JackettManager.autoAddPublicIndexers(ext);
                        return Optional.of(ext);
                    }
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return Optional.<JackettManager.Info>empty(); }
                }
                System.err.println("No Jackett API key found in " + cfg.jackettConfigDir() + "; using default key " + JackettManager.DEFAULT_API_KEY);
                JackettManager.Info ext = new JackettManager.Info(cfg.jackettUrl(), JackettManager.DEFAULT_API_KEY);
                JackettManager.autoAddPublicIndexers(ext);
                return Optional.of(ext);
            }));
        }
        SearchService service = new SearchService(Engines.builtin((n, d) -> cfg.engineUrls().getOrDefault(n, d), n -> !cfg.disabledEngines().contains(n)), jackett, stats);
        EventBus events = new EventBus();
        GroupManager groups = new GroupManager(store, events::publish, cfg.settingDefaults(), null, new MlDhtClient(cfg.dataDir().resolve("dht")), System::currentTimeMillis, new Random(), true);
        groups.load();
        groups.startSweeper();
        WebServer web = new WebServer(cfg.port(), service, stats, groups, events);
        web.setJackett(jackett);
        int strays = com.torrentizer.ytdlp.YtDlpDownloads.killStrays();
        if (strays > 0) System.err.println("killed " + strays + " leftover yt-dlp process(es)");
        com.torrentizer.ytdlp.YtDlp ytdlp = new com.torrentizer.ytdlp.YtDlp(cfg.dataDir(), System.getenv("YTDLP_PATH"));
        com.torrentizer.ytdlp.YtDlpDownloads ytDownloads = new com.torrentizer.ytdlp.YtDlpDownloads(ytdlp, () -> java.nio.file.Path.of(groups.completedDir()),
                cfg.downloadDir().resolve("yt-dlp"), 2, events::publish);
        for (java.nio.file.Path d : new java.nio.file.Path[] {cfg.dataDir(), cfg.downloadDir().resolve("yt-dlp")}) {
            try { java.nio.file.Files.createDirectories(d); } catch (java.io.IOException e) { System.err.println("could not create folder " + d + ": " + e.getMessage()); }
        }
        ytDownloads.restore(new com.torrentizer.ytdlp.YtDlpDownloads.Persist() {
            @Override public void save(String id, long createdAt, String json) { store.saveYt(id, createdAt, json); }
            @Override public void delete(String id) { store.deleteYt(id); }
            @Override public java.util.List<String> load() { return store.loadYt(); }
        });
        web.setYtDlp(ytdlp, ytDownloads);
        web.start();
        JackettManager jm = embedded;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (jm != null) jm.stop(); web.close(); ytDownloads.close(); groups.close(); db.close(); }));
        System.err.println("Listening on port " + web.port() + " (Jackett: " + cfg.jackettUrl() + ")");
        Thread.currentThread().join();
        return 0;
    }
}
