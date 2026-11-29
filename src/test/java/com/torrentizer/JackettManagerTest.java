package com.torrentizer;

import com.sun.net.httpserver.HttpServer;
import com.torrentizer.jackett.JackettManager;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JackettManagerTest {
    /** Fake Jackett: the admin API answers with an empty body unless the dashboard cookie is sent (as the real one does). */
    @Test void listIndexersNeedsDashboardSessionCookie() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/UI/Dashboard", x -> {
            x.getResponseHeaders().add("Set-Cookie", "Jackett=abc; path=/");
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        s.createContext("/api/v2.0/indexers", x -> {
            String cookie = x.getRequestHeaders().getFirst("Cookie");
            byte[] b = (cookie != null && cookie.contains("Jackett=abc")
                    ? "[{\"id\":\"1337x\",\"name\":\"1337x\",\"type\":\"public\",\"configured\":true},"
                      + "{\"id\":\"foo\",\"name\":\"Foo\",\"type\":\"private\",\"configured\":false}]"
                    : "").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
            if (b.length > 0) x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        try {
            var info = new JackettManager.Info("http://127.0.0.1:" + s.getAddress().getPort(), "key");
            List<JackettManager.Idx> all = JackettManager.listIndexers(info);
            assertEquals(2, all.size());
            assertEquals(1, all.stream().filter(JackettManager.Idx::configured).count());
        } finally {
            s.stop(0);
        }
    }

    @Test void preparesOwnConfigWithStableKey(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        JackettManager m = new JackettManager(dir, 19117);
        java.lang.reflect.Method pc = JackettManager.class.getDeclaredMethod("prepareConfig");
        pc.setAccessible(true);
        String k1 = (String) pc.invoke(m);
        assertEquals(32, k1.length());
        assertEquals(k1, pc.invoke(new JackettManager(dir, 19117)));
        assertEquals(k1, JackettManager.readApiKey(dir.resolve("data")));
        assertTrue(java.nio.file.Files.readString(dir.resolve("data/ServerConfig.json")).contains("19117"));
        assertNull(JackettManager.readApiKey(dir.resolve("missing")));
    }
}
