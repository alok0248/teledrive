package com.teledrive.android;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Minimal FTP client for TeleDrive's built-in FTP server.
 * Supports what the server offers: PASV/EPSV, MLSD, SIZE, RETR (with REST), STOR, DELE, MKD, RMD, RNFR/RNTO.
 */
public class FtpClient implements Closeable {

    public static class Entry {
        public String name;
        public String path;
        public boolean dir;
        public long size;
        public long mtime;
    }

    private static class Reply {
        int code;
        String text = "";
    }

    public interface Progress {
        void onProgress(long done, long total);
    }

    public interface Cancel {
        boolean isCancelled();
    }

    private Socket ctrl;
    private BufferedReader in;
    private BufferedWriter out;
    private String host;
    private int port;
    private int timeoutMs = 20000;

    public boolean isConnected() {
        return ctrl != null && ctrl.isConnected() && !ctrl.isClosed();
    }

    public void connect(String host, int port) throws IOException {
        close();
        this.host = host;
        this.port = port;
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(60000);
        s.setKeepAlive(true);
        ctrl = s;
        in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
        Reply r = readReply();
        if (r.code != 220) throw new IOException(errorText(r, "Unexpected server reply"));
    }

    public void login(String user, String pass) throws IOException {
        Reply r = command("USER " + user);
        if (r.code == 331 || r.code == 332) r = command("PASS " + pass);
        if (r.code != 230) throw new IOException(errorText(r, "Login failed"));
        r = command("TYPE I");
        if (r.code / 100 != 2) throw new IOException(errorText(r, "Could not switch to binary mode"));
    }

    /** Lists a folder (absolute path). Uses CWD + MLSD so folder names with spaces work. */
    public List<Entry> list(String path) throws IOException {
        Reply cwd = command("CWD " + path);
        if (cwd.code != 250 && cwd.code != 200) throw new IOException(errorText(cwd, "Cannot open folder"));
        Socket data = openData();
        List<Entry> result = new ArrayList<>();
        try {
            Reply r = command("MLSD");
            if (r.code != 150 && r.code != 125) throw new IOException(errorText(r, "Listing failed"));
            try (BufferedReader dr = new BufferedReader(new InputStreamReader(data.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = dr.readLine()) != null) {
                    Entry e = parseMlsd(line, path);
                    if (e != null) result.add(e);
                }
            }
            Reply done = readReply();
            if (done.code / 100 != 2) throw new IOException(errorText(done, "Listing failed"));
        } finally {
            try { data.close(); } catch (IOException ignored) { }
        }
        Collections.sort(result, (a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return result;
    }

    public long size(String path) throws IOException {
        Reply r = command("SIZE " + path);
        if (r.code == 213) {
            try { return Long.parseLong(r.text.trim()); } catch (NumberFormatException ignored) { }
        }
        throw new IOException(errorText(r, "Cannot read file size"));
    }

    public void download(String path, OutputStream os, Progress p, Cancel c) throws IOException {
        download(path, 0, os, -1, p, c);
    }

    /**
     * Streams path from byte offset. If maxBytes >= 0 it stops after that many bytes
     * (closing the data connection early; the server's 426 reply is consumed and ignored).
     */
    public void download(String path, long offset, OutputStream os, long maxBytes, Progress p, Cancel c) throws IOException {
        Socket data = openData();
        boolean stopped = false;
        boolean cancelled = false;
        try {
            if (offset > 0) {
                Reply rest = command("REST " + offset);
                if (rest.code != 350) throw new IOException(errorText(rest, "Cannot seek"));
            }
            Reply r = command("RETR " + path);
            if (r.code != 150 && r.code != 125) throw new IOException(errorText(r, "Download failed"));
            InputStream is = data.getInputStream();
            byte[] buf = new byte[64 * 1024];
            long got = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                if (c != null && c.isCancelled()) { cancelled = true; stopped = true; break; }
                int wn = n;
                if (maxBytes >= 0 && got + n > maxBytes) { wn = (int) Math.max(0, maxBytes - got); stopped = true; }
                if (wn > 0) os.write(buf, 0, wn);
                got += wn;
                if (p != null) p.onProgress(got, maxBytes >= 0 ? maxBytes : -1);
                if (stopped) break;
            }
        } finally {
            try { data.close(); } catch (IOException ignored) { }
        }
        Reply done = readReply();
        if (cancelled) throw new IOException("Cancelled");
        if (!stopped && done.code / 100 != 2) throw new IOException(errorText(done, "Download failed"));
    }

    /**
     * Opens a streaming read of path from byte offset. The returned stream reads straight from the
     * data socket; closing it aborts the transfer. Intended for a dedicated connection per stream.
     */
    public InputStream openStream(String path, long offset) throws IOException {
        final Socket data = openData();
        try {
            if (offset > 0) {
                Reply rest = command("REST " + offset);
                if (rest.code != 350) throw new IOException(errorText(rest, "Cannot seek"));
            }
            Reply r = command("RETR " + path);
            if (r.code != 150 && r.code != 125) throw new IOException(errorText(r, "Download failed"));
        } catch (IOException e) {
            try { data.close(); } catch (IOException ignored) { }
            throw e;
        }
        return new InputStream() {
            private final InputStream base = data.getInputStream();
            @Override public int read() throws IOException { return base.read(); }
            @Override public int read(byte[] b) throws IOException { return base.read(b); }
            @Override public int read(byte[] b, int off, int len) throws IOException { return base.read(b, off, len); }
            @Override public int available() throws IOException { return base.available(); }
            @Override public void close() throws IOException {
                try { base.close(); } catch (IOException ignored) { }
                try { data.close(); } catch (IOException ignored) { }
            }
        };
    }

    public void upload(String path, InputStream is, long totalSize, Progress p) throws IOException {
        Socket data = openData();
        try {
            Reply r = command("STOR " + path);
            if (r.code != 150 && r.code != 125) throw new IOException(errorText(r, "Upload failed"));
            OutputStream os = data.getOutputStream();
            byte[] buf = new byte[64 * 1024];
            long sent = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
                sent += n;
                if (p != null) p.onProgress(sent, totalSize);
            }
            os.flush();
        } finally {
            try { data.close(); } catch (IOException ignored) { }
        }
        Reply done = readReply();
        if (done.code / 100 != 2) throw new IOException(errorText(done, "Upload failed"));
    }

    public void mkdir(String path) throws IOException {
        Reply r = command("MKD " + path);
        if (r.code / 100 != 2) throw new IOException(errorText(r, "Could not create folder"));
    }

    public void deleteFile(String path) throws IOException {
        Reply r = command("DELE " + path);
        if (r.code / 100 != 2) throw new IOException(errorText(r, "Could not delete file"));
    }

    public void deleteDir(String path) throws IOException {
        Reply r = command("RMD " + path);
        if (r.code / 100 != 2) throw new IOException(errorText(r, "Could not delete folder"));
    }

    public void rename(String from, String to) throws IOException {
        Reply r = command("RNFR " + from);
        if (r.code != 350) throw new IOException(errorText(r, "Could not rename"));
        r = command("RNTO " + to);
        if (r.code / 100 != 2) throw new IOException(errorText(r, "Could not rename"));
    }

    @Override
    public void close() {
        try { if (ctrl != null) ctrl.close(); } catch (IOException ignored) { }
        ctrl = null;
        in = null;
        out = null;
    }

    // ---------- internals ----------

    private Reply command(String line) throws IOException {
        if (out == null) throw new IOException("Not connected");
        out.write(line);
        out.write("\r\n");
        out.flush();
        return readReply();
    }

    private Reply readReply() throws IOException {
        if (in == null) throw new IOException("Not connected");
        Reply r = new Reply();
        r.code = -1;
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if (line.length() >= 3
                    && Character.isDigit(line.charAt(0))
                    && Character.isDigit(line.charAt(1))
                    && Character.isDigit(line.charAt(2))) {
                int code = Integer.parseInt(line.substring(0, 3));
                if (r.code == -1) r.code = code;
                boolean last = line.length() == 3 || line.charAt(3) == ' ';
                if (line.length() > 4) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line.substring(4));
                }
                if (last) break;
            } else {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        if (line == null && r.code == -1) throw new IOException("Connection closed by server");
        r.text = sb.toString();
        return r;
    }

    private Socket openData() throws IOException {
        Reply r = command("PASV");
        if (r.code == 227) {
            int a = r.text.indexOf('(');
            int b = r.text.indexOf(')', a + 1);
            if (a >= -1 && b > a) {
                String[] p = r.text.substring(a + 1, b).split(",");
                if (p.length >= 6) {
                    try {
                        String ip = p[0].trim() + "." + p[1].trim() + "." + p[2].trim() + "." + p[3].trim();
                        int dp = Integer.parseInt(p[4].trim()) * 256 + Integer.parseInt(p[5].trim());
                        String dataHost = (ip.startsWith("127.") || ip.equals("0.0.0.0")) ? host : ip;
                        Socket d = new Socket();
                        try {
                            d.connect(new InetSocketAddress(dataHost, dp), timeoutMs);
                            d.setSoTimeout(60000);
                            return d;
                        } catch (IOException e) {
                            try { d.close(); } catch (IOException ignored) { }
                        }
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        r = command("EPSV");
        if (r.code == 229) {
            int a = r.text.indexOf("(|||");
            int b = a < 0 ? -1 : r.text.indexOf('|', a + 4);
            if (a >= 0 && b > a) {
                try {
                    int dp = Integer.parseInt(r.text.substring(a + 4, b));
                    Socket d = new Socket();
                    d.connect(new InetSocketAddress(host, dp), timeoutMs);
                    d.setSoTimeout(60000);
                    return d;
                } catch (NumberFormatException ignored) { }
            }
        }
        throw new IOException("Could not open data connection");
    }

    private static Entry parseMlsd(String line, String dir) {
        int sp = line.indexOf(' ');
        if (sp <= 0) return null;
        String facts = line.substring(0, sp);
        String name = line.substring(sp + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return null;
        Entry e = new Entry();
        e.name = name;
        for (String f : facts.split(";")) {
            int eq = f.indexOf('=');
            if (eq <= 0) continue;
            String k = f.substring(0, eq).trim().toLowerCase(Locale.US);
            String v = f.substring(eq + 1).trim();
            if (k.equals("type")) e.dir = v.equalsIgnoreCase("dir");
            else if (k.equals("size")) {
                try { e.size = Long.parseLong(v); } catch (NumberFormatException ignored) { }
            } else if (k.equals("modify")) {
                e.mtime = parseMlsdTime(v);
            }
        }
        e.path = joinPath(dir, name);
        return e;
    }

    private static long parseMlsdTime(String v) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            String s = v.length() > 14 ? v.substring(0, 14) : v;
            Date d = f.parse(s, new ParsePosition(0));
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    public static String joinPath(String dir, String name) {
        if (dir == null || dir.isEmpty() || dir.equals("/")) return "/" + name;
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    private static String errorText(Reply r, String fallback) {
        String t = r.text == null ? "" : r.text.trim();
        if (t.isEmpty()) return fallback + " (error " + r.code + ")";
        int nl = t.indexOf('\n');
        if (nl >= 0) t = t.substring(0, nl);
        return fallback + ": " + t;
    }
}
