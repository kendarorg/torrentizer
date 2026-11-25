package com.torrentizer.storage;

import org.sqlite.SQLiteConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/**
 * SQLite in WAL mode. One platform thread owns the only write connection and commits queued writes in batches; reads run
 * on a small pool of platform threads with read-only connections. The JDBC driver makes native calls, so nothing here
 * runs on virtual threads (callers on virtual threads just wait for the result).
 */
public final class Db implements AutoCloseable {
    @FunctionalInterface
    public interface WriteOp { void run(Connection c) throws SQLException; }

    @FunctionalInterface
    public interface ReadOp<T> { T run(Connection c) throws SQLException; }

    public static final class DbException extends RuntimeException {
        public DbException(Throwable cause) { super(cause.getMessage(), cause); }
    }

    private record Job(WriteOp op, CompletableFuture<Void> done) {}

    private static final Job POISON = new Job(null, null);
    private static final int MAX_BATCH = 256;
    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS content_groups(
              id TEXT PRIMARY KEY, name TEXT NOT NULL, query TEXT NOT NULL, filters TEXT NOT NULL,
              state TEXT NOT NULL, delete_data INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS candidates(
              group_id TEXT NOT NULL, hash TEXT NOT NULL, name TEXT, magnet TEXT, source TEXT, size_bytes INTEGER NOT NULL DEFAULT 0,
              trackers TEXT NOT NULL, state TEXT NOT NULL, promoted INTEGER NOT NULL DEFAULT 0, added_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL, last_peer_at INTEGER NOT NULL DEFAULT 0, seeders INTEGER NOT NULL DEFAULT 0,
              leechers INTEGER NOT NULL DEFAULT 0, reject_reason TEXT, PRIMARY KEY(group_id, hash));
            CREATE TABLE IF NOT EXISTS state_changes(
              id INTEGER PRIMARY KEY AUTOINCREMENT, group_id TEXT NOT NULL, hash TEXT, at INTEGER NOT NULL,
              from_state TEXT, to_state TEXT NOT NULL, note TEXT);
            CREATE INDEX IF NOT EXISTS state_changes_group ON state_changes(group_id, id);
            CREATE TABLE IF NOT EXISTS tracker_health(
              url TEXT PRIMARY KEY, state TEXT NOT NULL, failures INTEGER NOT NULL, next_attempt_at INTEGER NOT NULL,
              last_ok_at INTEGER NOT NULL, last_error TEXT);
            CREATE TABLE IF NOT EXISTS indexer_stats(
              name TEXT PRIMARY KEY, requests INTEGER NOT NULL, failures INTEGER NOT NULL, total_ms INTEGER NOT NULL, last_error TEXT);
            CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS download_progress(hash TEXT PRIMARY KEY, verified BLOB NOT NULL, updated_at INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS finished_downloads(
              hash TEXT PRIMARY KEY, group_id TEXT NOT NULL, name TEXT, size_bytes INTEGER NOT NULL DEFAULT 0,
              path TEXT NOT NULL, completed_at INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS yt_downloads(id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, data TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS auth(
              id INTEGER PRIMARY KEY CHECK(id = 1), username TEXT NOT NULL, salt BLOB NOT NULL, hash BLOB NOT NULL,
              iterations INTEGER NOT NULL, secret BLOB NOT NULL, created_at INTEGER NOT NULL);
            """;

    private final String url;
    private final LinkedBlockingQueue<Job> queue = new LinkedBlockingQueue<>();
    private final Connection writeConn;
    private final Thread writer;
    private final ExecutorService readers;
    private final ThreadLocal<Connection> readConn = new ThreadLocal<>();
    private final List<Connection> readConns = new ArrayList<>();
    private volatile boolean closed;

    public Db(Path file, int readThreads) {
        try {
            if (file.toAbsolutePath().getParent() != null) Files.createDirectories(file.toAbsolutePath().getParent());
            url = "jdbc:sqlite:" + file.toAbsolutePath();
            SQLiteConfig cfg = new SQLiteConfig();
            cfg.setJournalMode(SQLiteConfig.JournalMode.WAL);
            cfg.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
            cfg.setBusyTimeout(5000);
            writeConn = DriverManager.getConnection(url, cfg.toProperties());
            try (Statement st = writeConn.createStatement()) {
                for (String sql : SCHEMA.split(";")) if (!sql.isBlank()) st.execute(sql);
            }
            writeConn.setAutoCommit(false);
            writeConn.commit();
        } catch (Exception e) {
            throw new DbException(e);
        }
        writer = new Thread(this::writeLoop, "db-writer");
        writer.setDaemon(true);
        writer.start();
        readers = Executors.newFixedThreadPool(Math.max(1, readThreads), r -> {
            Thread t = new Thread(r, "db-reader");
            t.setDaemon(true);
            return t;
        });
    }

    /** Queues a write; the future completes once its batch is committed. Ops run in submission order. */
    public CompletableFuture<Void> write(WriteOp op) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        if (closed) {
            f.completeExceptionally(new IllegalStateException("database closed"));
            return f;
        }
        queue.add(new Job(op, f));
        return f;
    }

    /** Blocks until everything queued so far is committed. */
    public void flush() {
        write(c -> {}).join();
    }

    public <T> T read(ReadOp<T> op) {
        try {
            return readers.submit(() -> op.run(connection())).get();
        } catch (ExecutionException e) {
            throw new DbException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DbException(e);
        }
    }

    private Connection connection() throws SQLException {
        Connection c = readConn.get();
        if (c == null) {
            SQLiteConfig cfg = new SQLiteConfig();
            cfg.setReadOnly(true);
            cfg.setBusyTimeout(5000);
            c = DriverManager.getConnection(url, cfg.toProperties());
            readConn.set(c);
            synchronized (readConns) { readConns.add(c); }
        }
        return c;
    }

    private void writeLoop() {
        List<Job> batch = new ArrayList<>();
        boolean stop = false;
        while (!stop) {
            try {
                batch.clear();
                batch.add(queue.take());
                queue.drainTo(batch, MAX_BATCH - 1);
            } catch (InterruptedException e) {
                break;
            }
            stop = batch.remove(POISON);
            commit(batch);
        }
    }

    private void commit(List<Job> batch) {
        if (batch.isEmpty()) return;
        List<Job> ok = new ArrayList<>();
        try {
            for (Job j : batch) {
                Savepoint sp = writeConn.setSavepoint();
                try {
                    j.op().run(writeConn);
                    writeConn.releaseSavepoint(sp);
                    ok.add(j);
                } catch (Exception e) { // only this write is undone
                    writeConn.rollback(sp);
                    j.done().completeExceptionally(e);
                }
            }
            writeConn.commit();
            ok.forEach(j -> j.done().complete(null));
        } catch (SQLException e) {
            try { writeConn.rollback(); } catch (SQLException ignored) {}
            ok.forEach(j -> j.done().completeExceptionally(e));
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        queue.add(POISON);
        try { writer.join(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        readers.shutdown();
        try { readers.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (readConns) {
            for (Connection c : readConns) try { c.close(); } catch (SQLException ignored) {}
        }
        try { writeConn.close(); } catch (SQLException ignored) {}
    }
}
