package com.torrentizer.ytdlp;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A minimal passive-mode FTP client that can resume a download (REST). Binary transfers of one file only. */
final class Ftp implements Closeable {
    private static final int CONNECT_MS = 30_000, READ_MS = 60_000;
    private static final Pattern PASV = Pattern.compile("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)");
    private static final Pattern EPSV = Pattern.compile("\\(\\|\\|\\|(\\d+)\\|\\)");

    private final Socket control;
    private final BufferedReader in;
    private final java.io.OutputStream out;
    private final String host;
    private Socket data;
    /** Set by {@link #retrieve}: false when the server refused to resume, so the data starts at byte 0. */
    boolean resumed;

    private Ftp(Socket control, String host) throws IOException {
        this.control = control; this.host = host;
        in = new BufferedReader(new InputStreamReader(control.getInputStream(), StandardCharsets.ISO_8859_1));
        out = control.getOutputStream();
    }

    /** Connects and logs in with the credentials of the URL (anonymous when none). */
    static Ftp open(URI uri) throws IOException {
        String host = uri.getHost();
        if (host == null) throw new IOException("invalid FTP URL");
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, uri.getPort() > 0 ? uri.getPort() : 21), CONNECT_MS);
        s.setSoTimeout(READ_MS);
        Ftp f = new Ftp(s, host);
        try {
            f.expect(f.read(), 220);
            String user = "anonymous", pass = "anonymous@";
            if (uri.getRawUserInfo() != null) {
                String[] ui = uri.getRawUserInfo().split(":", 2);
                user = URLDecoder.decode(ui[0], StandardCharsets.UTF_8);
                pass = ui.length > 1 ? URLDecoder.decode(ui[1], StandardCharsets.UTF_8) : "";
            }
            String r = f.cmd("USER " + user);
            if (code(r) == 331) r = f.cmd("PASS " + pass);
            f.expect(r, 230);
            f.expect(f.cmd("TYPE I"), 200);
            return f;
        } catch (IOException | RuntimeException e) { f.close(); throw e; }
    }

    /** Size of the file, or -1 when the server can't tell. */
    long size(String path) throws IOException {
        String r = cmd("SIZE " + clean(path));
        if (code(r) != 213) return -1;
        try { return Long.parseLong(r.substring(4).trim()); } catch (NumberFormatException e) { return -1; }
    }

    /** Opens the data connection for the file, starting at {@code offset} when the server supports REST. */
    InputStream retrieve(String path, long offset) throws IOException {
        openData();
        resumed = false;
        if (offset > 0) {
            int c = code(cmd("REST " + offset));
            if (c == 350) resumed = true;
        }
        String r = cmd("RETR " + clean(path));
        int c = code(r);
        if (c != 125 && c != 150) { closeData(); throw new Fatal("FTP: " + r.trim()); }
        InputStream ds = data.getInputStream();
        return new InputStream() {
            @Override public int read() throws IOException { return ds.read(); }
            @Override public int read(byte[] b, int o, int l) throws IOException { return ds.read(b, o, l); }
            @Override public void close() throws IOException { Ftp.this.close(); }
        };
    }

    /** An error that retrying will not fix (missing file, access denied). */
    static final class Fatal extends IOException { Fatal(String m) { super(m); } }

    private void openData() throws IOException {
        String r = cmd("EPSV");
        int port;
        String addr = host;
        Matcher m;
        if (code(r) == 229 && (m = EPSV.matcher(r)).find()) port = Integer.parseInt(m.group(1));
        else {
            r = cmd("PASV");
            if (code(r) != 227 || !(m = PASV.matcher(r)).find()) throw new IOException("FTP: passive mode failed: " + r.trim());
            port = Integer.parseInt(m.group(5)) * 256 + Integer.parseInt(m.group(6));
        }
        Socket d = new Socket();
        d.connect(new InetSocketAddress(addr, port), CONNECT_MS); // the control host, not the (often private) address in the reply
        d.setSoTimeout(READ_MS);
        data = d;
    }

    private static String clean(String s) throws IOException {
        if (s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) throw new Fatal("invalid characters in FTP path");
        return s;
    }

    private String cmd(String line) throws IOException {
        clean(line);
        out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return read();
    }

    /** One (possibly multi-line) reply. */
    private String read() throws IOException {
        String first = in.readLine();
        if (first == null) throw new IOException("FTP: connection closed");
        StringBuilder sb = new StringBuilder(first);
        if (first.length() >= 4 && first.charAt(3) == '-') {
            String prefix = first.substring(0, 3) + " ";
            String l;
            while ((l = in.readLine()) != null) { sb.append('\n').append(l); if (l.startsWith(prefix)) break; }
        }
        return sb.toString();
    }

    private static int code(String reply) {
        try { return Integer.parseInt(reply.substring(0, 3)); } catch (RuntimeException e) { return -1; }
    }

    private void expect(String reply, int want) throws IOException {
        int c = code(reply);
        if (c == want) return;
        String m = "FTP: " + reply.trim();
        if (c == 530 || c == 550 || c == 553) throw new Fatal(m);
        throw new IOException(m);
    }

    private void closeData() { try { if (data != null) data.close(); } catch (IOException ignored) { /* closing */ } data = null; }

    @Override public void close() {
        closeData();
        try { control.close(); } catch (IOException ignored) { /* closing */ }
    }
}
