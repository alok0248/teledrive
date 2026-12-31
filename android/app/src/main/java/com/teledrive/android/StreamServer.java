package com.teledrive.android;

import com.teledrive.android.core.ActivityGate;
import com.teledrive.android.core.Vfs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Tiny HTTP server on 127.0.0.1 that streams any file from the TeleDrive virtual filesystem.
 * Android players and browsers can open http:// URLs (not FTP/SMB), and Range requests are
 * translated to seek offsets, so media plays/seek directly without downloading first.
 */
public class StreamServer {

    public interface Source {
        Vfs vfs();
    }

    private final Source source;
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running;

    public StreamServer(Source source) {
        this.source = source;
    }

    public synchronized int start() throws IOException {
        if (running && server != null) return server.getLocalPort();
        server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        running = true;
        thread = new Thread(this::acceptLoop, "teledrive-stream");
        thread.setDaemon(true);
        thread.start();
        return server.getLocalPort();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        server = null;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                Thread t = new Thread(() -> handle(s), "teledrive-stream-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = in.readLine();
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) { writeSimple(s, 400, "Bad Request"); return; }
            String method = parts[0];
            String target = parts[1];
            long rangeStart = -1, rangeEnd = -1;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                if (k.equals("range")) {
                    String r = v.toLowerCase(Locale.US);
                    if (r.startsWith("bytes=")) r = r.substring(6);
                    int comma = r.indexOf(',');
                    if (comma >= 0) r = r.substring(0, comma);
                    int dash = r.indexOf('-');
                    if (dash >= 0) {
                        String a = r.substring(0, dash).trim();
                        String b = r.substring(dash + 1).trim();
                        try { if (!a.isEmpty()) rangeStart = Long.parseLong(a); } catch (NumberFormatException ignored) { }
                        try { if (!b.isEmpty()) rangeEnd = Long.parseLong(b); } catch (NumberFormatException ignored) { }
                    }
                }
            }
            String resource = target;
            String path = null;
            int q = target.indexOf("?path=");
            if (q >= 0) {
                resource = target.substring(0, q);
                path = URLDecoder.decode(target.substring(q + 6), "UTF-8");
            }
            Vfs vfs = source.vfs();
            if (!resource.equals("/stream") || path == null || path.isEmpty() || vfs == null) {
                writeSimple(s, 404, "Not Found");
                return;
            }
            Vfs.Entry st;
            try {
                st = vfs.stat(path);
            } catch (IOException e) {
                writeSimple(s, 404, "Not Found");
                return;
            }
            if (st.dir) { writeSimple(s, 404, "Not Found"); return; }
            ActivityGate.folderUsed();
            long size = st.size;
            if (size <= 0) { writeSimple(s, 416, "Range Not Satisfiable"); return; }
            long start = rangeStart >= 0 ? rangeStart : 0;
            long end = (rangeStart >= 0 && rangeEnd >= 0 && rangeEnd < size) ? rangeEnd : size - 1;
            if (start < 0) start = 0;
            if (end >= size) end = size - 1;
            if (start > end) { writeSimple(s, 416, "Range Not Satisfiable"); return; }
            boolean partial = rangeStart >= 0;
            long length = end - start + 1;

            StringBuilder h = new StringBuilder();
            h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: ").append(mimeFor(path)).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            if (partial) {
                h.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(size).append("\r\n");
            }
            h.append("Content-Length: ").append(length).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            OutputStream os = s.getOutputStream();
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            os.flush();
            if ("HEAD".equalsIgnoreCase(method)) return;
            try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                InputStream is = vfs.openRead(path, start);
                try {
                    byte[] buf = new byte[64 * 1024];
                    long left = length;
                    while (left > 0) {
                        int n = is.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n <= 0) break;
                        lease.touch();
                        os.write(buf, 0, n);
                        left -= n;
                    }
                    os.flush();
                } finally {
                    try { is.close(); } catch (Exception ignored) { }
                }
            }
        } catch (Exception e) {
            try { writeSimple(s, 500, "Stream error"); } catch (Exception ignored) { }
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private static void writeSimple(Socket s, int code, String text) {
        try {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " " + text + "\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream os = s.getOutputStream();
            os.write(head.getBytes(StandardCharsets.ISO_8859_1));
            os.write(body);
            os.flush();
        } catch (IOException ignored) { }
    }

    public static String mimeFor(String name) {
        String n = name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "avi": return "video/x-msvideo";
            case "mov": return "video/quicktime";
            case "3gp": return "video/3gpp";
            case "ts": return "video/mp2t";
            case "mp3": return "audio/mpeg";
            case "m4a": case "aac": return "audio/mp4";
            case "wav": return "audio/wav";
            case "flac": return "audio/flac";
            case "ogg": case "oga": case "opus": return "audio/ogg";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "pdf": return "application/pdf";
            case "txt": case "srt": case "m3u": case "json": case "xml": return "text/plain; charset=utf-8";
            case "html": case "htm": return "text/html; charset=utf-8";
            default: return "application/octet-stream";
        }
    }
}
