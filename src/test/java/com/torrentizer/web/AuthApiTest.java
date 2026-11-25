package com.torrentizer.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.torrentizer.auth.AuthService;
import com.torrentizer.config.ServerConfig;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class AuthApiTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;
    Db db;
    Store store;
    GroupManager gm;
    WebServer web;
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    final HttpClient http = HttpClient.newHttpClient();

    final DhtClient dht = new DhtClient() {
        public List<InetSocketAddress> lookup(String hash, Duration timeout) throws IOException { return List.of(); }
    };

    @BeforeEach void setUp() throws IOException {
        db = new Db(dir.resolve("a.db"), 2);
        store = new Store(db);
        gm = new GroupManager(store, new EventBus()::publish, Map.of("startSpreadSec", "0"), u -> null, dht, System::currentTimeMillis, new Random(1), false);
        web = new WebServer(0, null, null, gm, new EventBus());
        web.setAuth(new AuthService(store, now::get));
        web.start();
    }

    @AfterEach void tearDown() {
        web.close();
        gm.close();
        db.close();
    }

    record Res(int status, JsonNode body, String setCookie) {
        String session() { return setCookie == null ? null : setCookie.split(";")[0]; }
    }

    Res call(String method, String path, String body, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + path));
        b.header("Content-Type", "application/json");
        if (cookie != null) b.header("Cookie", cookie);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), JSON.readTree(r.body()), r.headers().firstValue("Set-Cookie").orElse(null));
    }

    static String creds(String u, String p) { return "{\"username\":\"" + u + "\",\"password\":\"" + p + "\"}"; }

    @Test void apiIsLockedUntilTheLoginIsCreated() throws Exception {
        Res r = call("GET", "/api/settings", null, null);
        assertEquals(401, r.status());
        assertTrue(r.body().path("setup").asBoolean());
        assertEquals(200, call("GET", "/api/health", null, null).status());
        JsonNode s = call("GET", "/api/auth/status", null, null).body();
        assertFalse(s.path("configured").asBoolean());
        assertFalse(s.path("authenticated").asBoolean());
    }

    @Test void staticPagesStayPublic() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
    }

    @Test void firstSetupCreatesTheLoginAndSignsIn() throws Exception {
        Res r = call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        assertEquals(200, r.status());
        assertNotNull(r.session());
        assertTrue(r.setCookie().contains("HttpOnly"));
        assertTrue(r.setCookie().contains("SameSite=Strict"));
        assertEquals(200, call("GET", "/api/settings", null, r.session()).status());
        assertTrue(call("GET", "/api/auth/status", null, r.session()).body().path("authenticated").asBoolean());
        Res again = call("GET", "/api/settings", null, null);
        assertEquals(401, again.status());
        assertFalse(again.body().path("setup").asBoolean());
    }

    @Test void setupWorksOnlyOnce() throws Exception {
        assertEquals(200, call("POST", "/api/auth/setup", creds("admin", "correct horse"), null).status());
        assertEquals(409, call("POST", "/api/auth/setup", creds("evil", "another password"), null).status());
        assertEquals(401, call("POST", "/api/auth/login", creds("evil", "another password"), null).status());
    }

    @Test void setupRejectsEmptyUsernameAndShortPassword() throws Exception {
        assertEquals(400, call("POST", "/api/auth/setup", creds("", "correct horse"), null).status());
        assertEquals(400, call("POST", "/api/auth/setup", creds("admin", "short"), null).status());
        assertFalse(call("GET", "/api/auth/status", null, null).body().path("configured").asBoolean());
    }

    @Test void loginChecksUsernameAndPassword() throws Exception {
        call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        assertEquals(401, call("POST", "/api/auth/login", creds("admin", "wrong password"), null).status());
        assertEquals(401, call("POST", "/api/auth/login", creds("someone", "correct horse"), null).status());
        Res ok = call("POST", "/api/auth/login", creds("admin", "correct horse"), null);
        assertEquals(200, ok.status());
        assertEquals(200, call("GET", "/api/groups", null, ok.session()).status());
    }

    @Test void tooManyFailuresLockTheClientOutEvenWithTheRightPassword() throws Exception {
        call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        for (int i = 0; i < 4; i++) assertEquals(401, call("POST", "/api/auth/login", creds("admin", "nope nope nope"), null).status());
        assertEquals(429, call("POST", "/api/auth/login", creds("admin", "nope nope nope"), null).status());
        assertEquals(429, call("POST", "/api/auth/login", creds("admin", "correct horse"), null).status());
        now.addAndGet(61_000);
        assertEquals(200, call("POST", "/api/auth/login", creds("admin", "correct horse"), null).status());
    }

    @Test void logoutClearsTheCookie() throws Exception {
        Res r = call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        Res out = call("POST", "/api/auth/logout", "{}", r.session());
        assertTrue(out.setCookie().contains("Max-Age=0"));
    }

    @Test void forgedAndExpiredSessionsAreRejected() throws Exception {
        Res r = call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        String token = r.session().substring(r.session().indexOf('=') + 1);
        String expiry = token.substring(0, token.indexOf('.'));
        assertEquals(401, call("GET", "/api/groups", null, "torrentizer_session=" + expiry + ".AAAA").status());
        assertEquals(401, call("GET", "/api/groups", null, "torrentizer_session=99999999999999.AAAA").status());
        assertEquals(401, call("GET", "/api/groups", null, "torrentizer_session=garbage").status());
        now.addAndGet(AuthService.SESSION_MS + 1000);
        assertEquals(401, call("GET", "/api/groups", null, r.session()).status());
    }

    @Test void resetPasswordRemovesTheLoginAndEndsAllSessions() throws Exception {
        Res r = call("POST", "/api/auth/setup", creds("admin", "correct horse"), null);
        // the reset runs in a second connection to the same file, like a second process (docker compose run ... --reset-password)
        try (Db other = new Db(dir.resolve("a.db"), 1)) { AuthService.reset(new Store(other)); }
        now.addAndGet(3000); // the service re-reads the row every 2 s
        assertEquals(401, call("GET", "/api/groups", null, r.session()).status());
        assertFalse(call("GET", "/api/auth/status", null, null).body().path("configured").asBoolean());
        Res again = call("POST", "/api/auth/setup", creds("admin", "new password"), null);
        assertEquals(200, again.status());
        assertEquals(401, call("GET", "/api/groups", null, r.session()).status()); // old cookie stays dead
        assertEquals(200, call("GET", "/api/groups", null, again.session()).status());
    }

    @Test void resetPasswordCommandWorksOnTheDataFolder() throws Exception {
        Path data = dir.resolve("data2");
        ServerConfig cfg = ServerConfig.load(k -> k.equals("DATA_DIR") ? data.toString() : null);
        try (Db d = new Db(data.resolve("torrentizer.db"), 1)) {
            Store s = new Store(d);
            new AuthService(s, now::get).setup("admin", "correct horse");
            assertTrue(s.loadAuth().isPresent());
            assertEquals(0, Server.resetPassword(cfg));
            assertFalse(s.loadAuth().isPresent());
        }
    }

    @Test void withoutAnAuthServiceTheApiIsOpen() throws Exception {
        web.setAuth(null);
        assertEquals(200, call("GET", "/api/groups", null, null).status());
        assertTrue(call("GET", "/api/auth/status", null, null).body().path("authenticated").asBoolean());
    }
}
