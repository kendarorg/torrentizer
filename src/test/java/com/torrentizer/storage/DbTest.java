package com.torrentizer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class DbTest {
    @TempDir Path dir;

    @Test void walModeAndWritesAreVisibleToReaders() {
        try (Db db = new Db(dir.resolve("t.db"), 2)) {
            assertEquals("wal", db.read(c -> { try (var rs = c.createStatement().executeQuery("PRAGMA journal_mode")) { rs.next(); return rs.getString(1); } }));
            db.write(c -> c.createStatement().execute("INSERT INTO settings(key,value) VALUES('a','1')")).join();
            assertEquals("1", new Store(db).loadSettings().get("a"));
        }
    }

    @Test void writesRunInOrderOnOneThreadAndAreBatched() {
        try (Db db = new Db(dir.resolve("t.db"), 1)) {
            List<String> threads = new ArrayList<>();
            List<Integer> order = new ArrayList<>();
            List<CompletableFuture<Void>> fs = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                int n = i;
                fs.add(db.write(c -> {
                    threads.add(Thread.currentThread().getName());
                    order.add(n);
                    c.createStatement().execute("INSERT INTO settings(key,value) VALUES('k" + n + "','v')");
                }));
            }
            fs.forEach(CompletableFuture::join);
            assertEquals(500, order.size());
            for (int i = 0; i < 500; i++) assertEquals(i, order.get(i));
            assertEquals(1, threads.stream().distinct().count());
            assertEquals("db-writer", threads.get(0));
            assertFalse(Thread.currentThread().isVirtual());
            assertEquals(500, new Store(db).loadSettings().size());
        }
    }

    @Test void failingWriteDoesNotAffectItsBatchNeighbours() {
        try (Db db = new Db(dir.resolve("t.db"), 1)) {
            var a = db.write(c -> c.createStatement().execute("INSERT INTO settings(key,value) VALUES('a','1')"));
            var bad = db.write(c -> { c.createStatement().execute("INSERT INTO settings(key,value) VALUES('b','1')"); throw new SQLException("boom"); });
            var dup = db.write(c -> c.createStatement().execute("INSERT INTO settings(key,value) VALUES('a','2')")); // primary key violation
            var d = db.write(c -> c.createStatement().execute("INSERT INTO settings(key,value) VALUES('d','1')"));
            a.join(); d.join();
            assertThrows(CompletionException.class, bad::join);
            assertThrows(CompletionException.class, dup::join);
            var s = new Store(db).loadSettings();
            assertEquals("1", s.get("a"));
            assertFalse(s.containsKey("b"));
            assertTrue(s.containsKey("d"));
        }
    }

    @Test void readsWorkFromVirtualThreadsAndCloseDrainsQueue() throws Exception {
        Db db = new Db(dir.resolve("t.db"), 2);
        Store store = new Store(db);
        store.saveSettings(java.util.Map.of("x", "y"));
        String[] out = new String[2];
        Thread t = Thread.ofVirtual().start(() -> {
            out[0] = store.loadSettings().get("x");
            out[1] = String.valueOf(Thread.currentThread().isVirtual());
        });
        t.join();
        assertEquals("y", out[0]);
        assertEquals("true", out[1]);
        var f = db.write(c -> c.createStatement().execute("INSERT INTO settings(key,value) VALUES('late','1')"));
        db.close();
        assertTrue(f.isDone() && !f.isCompletedExceptionally());
        try (Db again = new Db(dir.resolve("t.db"), 1)) {
            assertEquals("1", new Store(again).loadSettings().get("late"));
        }
    }
}
