package com.torrentizer.web;

import com.torrentizer.auth.AuthService;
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

    /** Removes the stored login. The next visit to the web UI asks for a new username and password. */
    static int resetPassword(ServerConfig cfg) {
        try (Db db = new Db(cfg.dataDir().resolve("torrentizer.db"), 1)) {
            Store store = new Store(db);
            boolean had = store.loadAuth().isPresent();
            AuthService.reset(store);
            System.out.println(had ? "The login was removed." : "There was no login set.");
            System.out.println("Start the application and open the web UI to choose a new username and password.");
            System.out.println("Do that soon: until then anybody who can reach the port can create the login.");
        }
        return 0;
    }

    public static int run(String... args) throws Exception {
        ServerConfig cfg = ServerConfig.load();
        if (java.util.Arrays.asList(args).contains("--reset-password")) return resetPassword(cfg);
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
        com.torrentizer.search.IndexerBlacklist blacklist = new com.torrentizer.search.IndexerBlacklist();
        String stored = store.loadSettings().get("indexers.blacklist");
        if (stored != null) blacklist.restore(java.util.Arrays.asList(stored.split("\n")));
        blacklist.onChange(l -> store.saveSettings(java.util.Map.of("indexers.blacklist", String.join("\n", l))));
        service.setBlacklist(blacklist);
        if (!"false".equalsIgnoreCase(System.getenv("UTP_ENABLED"))) {
            try {
                String up = System.getenv("UTP_PORT");
                com.torrentizer.utp.UtpMux mux = new com.torrentizer.utp.UtpMux(up == null || up.isBlank() ? 0 : Integer.parseInt(up.trim()));
                com.torrentizer.peer.PeerConnection.useUtp(mux);
                System.err.println("uTP enabled on UDP port " + mux.port());
            } catch (java.io.IOException | RuntimeException e) {
                System.err.println("uTP disabled: " + e.getMessage());
            }
        }
        EventBus events = new EventBus();
        GroupManager groups = new GroupManager(store, events::publish, cfg.settingDefaults(), null, new MlDhtClient(cfg.dataDir().resolve("dht")), System::currentTimeMillis, new Random(), true);
        groups.load();
        groups.startSweeper();
        groups.startAutoCheck(req -> {
            try { return service.search(req).results(); } catch (Exception e) { throw new RuntimeException(e); }
        });
        WebServer web = new WebServer(cfg.port(), service, stats, groups, events);
        web.setJackett(jackett);
        web.setBlacklist(blacklist);
        AuthService auth = new AuthService(store, System::currentTimeMillis);
        web.setAuth(auth);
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
        if (!auth.configured()) System.err.println("No login yet: open the web UI to choose a username and password.");
        Thread.currentThread().join();
        return 0;
    }
}
