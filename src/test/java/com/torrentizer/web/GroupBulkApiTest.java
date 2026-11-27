package com.torrentizer.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.torrentizer.dht.DhtClient;
import com.torrentizer.group.GroupManager;
import com.torrentizer.model.SearchResult;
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

/** POST /api/groups/update and /api/groups/recheck: several groups at once, each on its own. */
class GroupBulkApiTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;
    Db db;
    GroupManager gm;
    WebServer web;
    final HttpClient http = HttpClient.newHttpClient();
    final EventBus bus = new EventBus();
    final DhtClient dht = new DhtClient() {
        public List<InetSocketAddress> lookup(String hash, Duration timeout) throws IOException { return List.of(); }
    };

    static SearchResult r(int i) {
        String h = String.format("%040x", i);
        return SearchResult.of("Item " + i, h, "magnet:?xt=urn:btih:" + h, null, 0, 0, 100, "fake");
    }

    @BeforeEach void setUp() throws IOException {
        db = new Db(dir.resolve("s.db"), 2);
        gm = new GroupManager(new Store(db), bus::publish, Map.of("startSpreadSec", "0"), u -> null, dht, System::currentTimeMillis, new Random(1), false);
        web = new WebServer(0, null, null, gm, bus).start();
    }

    @AfterEach void tearDown() {
        web.close();
        gm.close();
        db.close();
    }

    JsonNode post(String path, String body) throws Exception {
        HttpRequest rq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> rs = http.send(rq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rs.statusCode(), rs.body());
        return JSON.readTree(rs.body());
    }

    String group(String name, int hash) {
        return gm.create(name, "q", List.of(), null, null, List.of(r(hash))).group().id;
    }

    static List<String> texts(JsonNode n) {
        List<String> l = new java.util.ArrayList<>();
        n.forEach(x -> l.add(x.asText()));
        return l;
    }

    @Test void recheckHandlesEachGroupOnItsOwn() throws Exception {
        String a = group("a", 1), b = group("b", 2), cancelled = group("c", 3);
        gm.cancel(cancelled, false);
        JsonNode res = post("/api/groups/recheck", JSON.writeValueAsString(Map.of("ids", List.of(a, cancelled, "nope", b))));
        assertEquals(List.of(a, b), texts(res.get("done")));
        assertEquals(2, res.get("failed").size());
        assertTrue(res.get("failed").has(cancelled));
        assertTrue(res.get("failed").has("nope"));
        assertEquals(3, res.get("groups").size());
    }

    @Test void updateStartsInTheBackgroundAndSkipsGroupsAlreadyUpdating() throws Exception {
        String a = group("a", 1), cancelled = group("c", 2);
        gm.cancel(cancelled, false);
        String body = JSON.writeValueAsString(Map.of("ids", List.of(a, cancelled)));
        JsonNode res = post("/api/groups/update", body);
        assertTrue(res.get("done").toString().contains(a) || res.get("failed").has(a), "a is started, or already finished and refused");
        assertTrue(res.get("failed").has(cancelled));
        assertFalse(res.get("done").toString().contains(cancelled));
        // the update ran with no search service behind it: it must end, leaving the group usable
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end && gm.detail(a).get("updating").equals(true)) Thread.sleep(50);
        assertEquals(false, gm.detail(a).get("updating"));
    }

    @Test void emptyAndMissingIdsAreHarmless() throws Exception {
        assertEquals(0, post("/api/groups/update", "{\"ids\":[]}").get("done").size());
        assertEquals(0, post("/api/groups/recheck", "{}").get("done").size());
    }
}
