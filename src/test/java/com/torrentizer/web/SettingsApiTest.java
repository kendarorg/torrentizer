package com.torrentizer.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.torrentizer.dht.DhtClient;
import com.torrentizer.group.GroupManager;
import com.torrentizer.storage.Db;
import com.torrentizer.storage.Store;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class SettingsApiTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;
    Db db;
    Store store;
    GroupManager gm;
    WebServer web;
    final HttpClient http = HttpClient.newHttpClient();
    final EventBus bus = new EventBus();

    final DhtClient dht = new DhtClient() {
        public List<InetSocketAddress> lookup(String hash, Duration timeout) throws IOException { return List.of(); }
    };

    GroupManager manager() {
        return new GroupManager(store, bus::publish, Map.of("startSpreadSec", "0"), u -> null, dht, System::currentTimeMillis, new Random(1), false);
    }

    @BeforeEach void setUp() throws IOException {
        db = new Db(dir.resolve("s.db"), 2);
        store = new Store(db);
        gm = manager();
        web = new WebServer(0, null, null, gm, bus).start();
    }

    @AfterEach void tearDown() {
        web.close();
        gm.close();
        db.close();
    }

    record Res(int status, JsonNode body) {}

    Res call(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + path));
        b.header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), JSON.readTree(r.body()));
    }

    @Test void readsAllSettingsIncludingTheNewOnes() throws Exception {
        Res r = call("GET", "/api/settings", null);
        assertEquals(200, r.status());
        for (String k : List.of("probeGlobalConnections", "probeHashConnections", "connectionsAdaptive", "connectionsMin", "connectionsMax",
                "pollActiveSec", "pollIdleSec", "pollSilentSec", "watchMinHours", "watchMaxHours", "dhtEnabled", "dhtRatePerMin", "dhtMinPeers")) {
            assertTrue(r.body().has(k), "missing " + k);
        }
        assertEquals("true", r.body().get("connectionsAdaptive").asText());
        assertEquals("6", r.body().get("dhtRatePerMin").asText());
    }

    @Test void changesApplyAtRuntimeAndArePersisted() throws Exception {
        Res r = call("POST", "/api/settings", "{\"dhtRatePerMin\":12,\"watchMinHours\":2,\"watchMaxHours\":3,\"connectionsAdaptive\":false,\"probeGlobalConnections\":120}");
        assertEquals(200, r.status());
        assertEquals("12", r.body().get("dhtRatePerMin").asText());
        assertEquals("false", r.body().get("connectionsAdaptive").asText());
        assertEquals(12, call("GET", "/api/settings", null).body().get("dhtRatePerMin").asInt());
        assertEquals(2 * 3_600_000L, gm.settings().watchMinMs());     // in force immediately
        assertEquals(120, gm.probeSettings().globalConnections());
        assertEquals(120, call("GET", "/api/connections", null).body().get("limit").asInt());
        assertFalse(call("GET", "/api/connections", null).body().get("adaptive").asBoolean());

        db.flush();
        assertEquals("12", store.loadSettings().get("dhtRatePerMin"));
        gm.close();
        gm = manager();                                                   // a restart reads them back
        assertEquals("12", gm.settingsMap().get("dhtRatePerMin"));
        assertEquals("false", gm.settingsMap().get("connectionsAdaptive"));
        assertEquals(3 * 3_600_000L, gm.settings().watchMaxMs());
    }

    @Test void adaptiveBoundsAreAppliedToTheBudget() throws Exception {
        assertEquals(200, call("GET", "/api/connections", null).body().get("limit").asInt()); // starts at the configured value
        Res r = call("POST", "/api/settings", "{\"connectionsMin\":300,\"connectionsMax\":400}");
        assertEquals(200, r.status());
        JsonNode c = call("GET", "/api/connections", null).body();
        assertTrue(c.get("adaptive").asBoolean());
        assertEquals(300, c.get("limit").asInt());                        // clamped into the new bounds
        assertEquals(300, c.get("min").asInt());
        assertEquals(400, c.get("max").asInt());
    }

    @Test void invalidChangesAreRejectedAndNothingChanges() throws Exception {
        Map<String, String> before = gm.settingsMap();
        for (String bad : List.of("{\"watchMinHours\":10,\"watchMaxHours\":2}", "{\"dhtRatePerMin\":0}", "{\"connectionsMin\":500,\"connectionsMax\":10}",
                "{\"probeGlobalConnections\":\"lots\"}", "{\"connectionsAdaptive\":\"maybe\"}", "{\"noSuchSetting\":1}", "{}")) {
            Res r = call("POST", "/api/settings", bad);
            assertEquals(400, r.status(), bad);
            assertTrue(r.body().has("error"));
        }
        assertEquals(before, gm.settingsMap());
        db.flush();
        assertTrue(store.loadSettings().isEmpty());
    }

    @Test void changesAreBroadcastToTheBrowsers() throws Exception {
        try (var sub = bus.subscribe()) {
            call("POST", "/api/settings", "{\"dhtMinPeers\":3}");
            boolean settings = false, connections = false;
            for (EventBus.Event e; (e = sub.queue.poll()) != null; ) {
                settings |= e.type().equals("settings");
                connections |= e.type().equals("connections");
            }
            assertTrue(settings && connections);
        }
    }

    @Test void trackersApiListsTheDhtAndEnableValidatesTheTracker() throws Exception {
        Res r = call("GET", "/api/trackers", null);
        assertEquals(200, r.status());
        assertEquals("dht", r.body().get(0).get("url").asText());
        assertEquals("UNKNOWN", r.body().get(0).get("state").asText());
        assertEquals(404, call("POST", "/api/trackers/enable", "{\"url\":\"udp://unknown:80\"}").status());
        assertEquals(200, call("POST", "/api/trackers/enable", "{\"url\":\"dht\"}").status());
        assertEquals(405, call("GET", "/api/trackers/enable", null).status());
    }
}
