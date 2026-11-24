package com.torrentizer.config;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Optional ~/.torrentizer/config.json: {"urls": {"PirateBay": "https://..."}, "disabled": ["TorLock"], "jackettAutoDownload": true} */
public class Config {
    public Map<String, String> urls = new HashMap<>();
    public Set<String> disabled = new HashSet<>();
    public boolean jackettAutoDownload = false;
    /** Downloads run at the same time (command line --parallel overrides). */
    public int parallelDownloads = 3;
    /** Default download directory (null = current dir). */
    public String outputDir;

    public static Path home() {
        return Path.of(System.getProperty("user.home"), ".torrentizer");
    }

    public static Config load() {
        return load(home().resolve("config.json"));
    }

    public static Config load(Path file) {
        if (!Files.exists(file)) return new Config();
        try {
            return new ObjectMapper().readValue(Files.readString(file), Config.class);
        } catch (IOException e) {
            System.err.println("Ignoring bad config " + file + ": " + e.getMessage());
            return new Config();
        }
    }

    public void save() throws IOException {
        Files.createDirectories(home());
        Files.writeString(home().resolve("config.json"),
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(this));
    }

    public String url(String engine, String def) {
        return urls.getOrDefault(engine, def);
    }

    public boolean enabled(String engine) {
        return !disabled.contains(engine);
    }
}
