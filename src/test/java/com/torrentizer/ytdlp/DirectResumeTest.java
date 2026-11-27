package com.torrentizer.ytdlp;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DirectResumeTest {
    @TempDir Path dir;

    private static byte[] data() {
        byte[] d = new byte[300_000];
        for (int i = 0; i < d.length; i++) d[i] = (byte) (i * 31 + i / 251);
        return d;
    }

    private YtDlpDownloads.Job await(YtDlpDownloads dl, String id, YtDlpDownloads.State want, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            var j = dl.list().stream().filter(m -> m.get("id").equals(id)).findFirst().orElseThrow();
            if (want.name().equals(j.get("state"))) return null;
            Thread.sleep(50);
        }
        fail("timed out waiting for " + want);
        return null;
    }

    @Test
    void httpDropIsRetriedFromTheBytesAlreadyDownloaded() throws Exception {
        byte[] data = data();
        AtomicInteger reqs = new AtomicInteger();
        java.util.List<String> ranges = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/f.bin", x -> {
            int n = reqs.incrementAndGet();
            String r = x.getRequestHeaders().getFirst("Range");
            ranges.add(String.valueOf(r));
            int from = 0;
            if (r != null) from = Integer.parseInt(r.replaceAll("[^0-9-]", "").split("-")[0]);
            x.getResponseHeaders().set("ETag", "\"v1\"");
            if (from > 0) x.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (data.length - 1) + "/" + data.length);
            x.sendResponseHeaders(from > 0 ? 206 : 200, data.length - from);
            try (var o = x.getResponseBody()) {
                int end = n == 1 ? from + 100_000 : data.length; // first request dies halfway
                o.write(data, from, end - from);
                o.flush();
            }
        });
        s.start();
        try (var dl = new YtDlpDownloads(new YtDlp(dir, "x"), () -> dir.resolve("out"), dir.resolve("tmp"), 1, (a, b) -> {})) {
            var job = dl.addDirect("http://127.0.0.1:" + s.getAddress().getPort() + "/f.bin", null);
            await(dl, job.id, YtDlpDownloads.State.DONE, 60_000);
            assertArrayEquals(data, Files.readAllBytes(Path.of(job.file)));
            assertEquals("bytes=100000-", ranges.get(1));
        } finally { s.stop(0); }
    }

    @Test
    void failedDownloadKeepsItsPartFileAndRestartContinues() throws Exception {
        byte[] data = data();
        AtomicInteger mode = new AtomicInteger(0); // 0: refuse (503), 1: serve
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/g.bin", x -> {
            if (mode.get() == 0) { x.sendResponseHeaders(404, -1); x.close(); return; }
            String r = x.getRequestHeaders().getFirst("Range");
            int from = r == null ? 0 : Integer.parseInt(r.replaceAll("[^0-9-]", "").split("-")[0]);
            if (from > 0) x.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (data.length - 1) + "/" + data.length);
            x.sendResponseHeaders(from > 0 ? 206 : 200, data.length - from);
            try (var o = x.getResponseBody()) { o.write(data, from, data.length - from); }
        });
        s.start();
        try (var dl = new YtDlpDownloads(new YtDlp(dir, "x"), () -> dir.resolve("out"), dir.resolve("tmp"), 1, (a, b) -> {})) {
            var job = dl.addDirect("http://127.0.0.1:" + s.getAddress().getPort() + "/g.bin", null);
            await(dl, job.id, YtDlpDownloads.State.FAILED, 30_000); // 404 is not retried
            Files.createDirectories(dir.resolve("tmp"));
            Path part = dir.resolve("tmp").resolve(job.id + ".part");
            Files.write(part, java.util.Arrays.copyOf(data, 120_000)); // what an earlier attempt left
            assertTrue(dl.resumableFiles().contains(part.toAbsolutePath().normalize()));
            mode.set(1);
            dl.retry(job.id);
            await(dl, job.id, YtDlpDownloads.State.DONE, 30_000);
            assertArrayEquals(data, Files.readAllBytes(Path.of(job.file)));
        } finally { s.stop(0); }
    }

    @Test
    void ftpResumesWithRest() throws Exception {
        byte[] data = data();
        java.util.List<String> cmds = new java.util.concurrent.CopyOnWriteArrayList<>();
        var ctl = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(() -> {
            try {
                while (true) {
                    var c = ctl.accept();
                    Thread.startVirtualThread(() -> {
                        try (c; var r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream())); var w = new java.io.PrintWriter(c.getOutputStream(), true)) {
                            w.print("220 hi\r\n"); w.flush();
                            java.net.ServerSocket pasv = null; int rest = 0; String l;
                            while ((l = r.readLine()) != null) {
                                cmds.add(l);
                                String u = l.toUpperCase();
                                if (u.startsWith("USER")) w.print("331 pw\r\n");
                                else if (u.startsWith("PASS")) w.print("230 ok\r\n");
                                else if (u.startsWith("TYPE")) w.print("200 ok\r\n");
                                else if (u.startsWith("SIZE")) w.print("213 " + data.length + "\r\n");
                                else if (u.startsWith("EPSV")) { pasv = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()); w.print("229 Entering (|||" + pasv.getLocalPort() + "|)\r\n"); }
                                else if (u.startsWith("REST")) { rest = Integer.parseInt(l.substring(5).trim()); w.print("350 ok\r\n"); }
                                else if (u.startsWith("RETR")) {
                                    w.print("150 go\r\n"); w.flush();
                                    try (var d = pasv.accept()) { d.getOutputStream().write(data, rest, data.length - rest); }
                                    pasv.close(); w.print("226 done\r\n");
                                } else w.print("500 ?\r\n");
                                w.flush();
                            }
                        } catch (Exception ignored) { /* test server */ }
                    });
                }
            } catch (Exception ignored) { /* closed */ }
        });
        try (Ftp f = Ftp.open(java.net.URI.create("ftp://127.0.0.1:" + ctl.getLocalPort() + "/pub/h.bin"))) {
            assertEquals(data.length, f.size("/pub/h.bin"));
            byte[] got = f.retrieve("/pub/h.bin", 120_000).readAllBytes();
            assertTrue(f.resumed);
            assertArrayEquals(java.util.Arrays.copyOfRange(data, 120_000, data.length), got);
            assertTrue(cmds.contains("REST 120000"));
        } finally { ctl.close(); }
    }
}
