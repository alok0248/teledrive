package com.teledrive.android.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

/** Multi-user FTP server exposing a VfsRouter to the local network. Pure Java. */
public class FtpServerCore {

    public interface Log { void log(String msg); }

    public static class SessionInfo {
        public String protocol = "FTP";
        public String user;
        public String ip;
        public long since;
    }

    private final int port;
    private final String bindHost;
    private final VfsRouter router;
    private final UserStore users;
    private final File tempDir;
    private final Log log;
    private volatile boolean running;
    private volatile ServerSocket server;
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final Map<Client, SessionInfo> sessions = new ConcurrentHashMap<>();

    public FtpServerCore(int port, String bindHost, VfsRouter router, UserStore users, File tempDir, Log log) {
        this.port = port;
        this.bindHost = bindHost;
        this.router = router;
        this.users = users;
        this.tempDir = tempDir;
        this.log = log;
    }

    public int start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(bindHost, port), 32);
        running = true;
        Thread t = new Thread(this::acceptLoop, "ftp-accept");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        for (Client c : new ArrayList<>(clients)) c.close();
        clients.clear();
        sessions.clear();
    }

    public int port() { return server != null ? server.getLocalPort() : port; }

    public List<SessionInfo> sessions() { return new ArrayList<>(sessions.values()); }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                Client c = new Client(s);
                clients.add(c);
                Thread t = new Thread(c, "ftp-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private class Client implements Runnable {
        final Socket sock;
        final String ip;
        BufferedReader in;
        BufferedWriter out;
        volatile boolean closed;
        ShareUser user;
        ScopedVfs vfs;
        String pendingUser;
        int fails;
        String cwd = "/";
        long rest = 0;
        String renameFrom;
        ServerSocket pasv;

        Client(Socket s) {
            sock = s;
            ip = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
        }

        public void run() {
            try {
                sock.setSoTimeout(30 * 60 * 1000);
                in = new BufferedReader(new InputStreamReader(new BufferedInputStream(sock.getInputStream()), StandardCharsets.UTF_8));
                out = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(sock.getOutputStream()), StandardCharsets.UTF_8));
                reply(220, "TeleDrive FTP ready");
                String line;
                while (!closed && (line = in.readLine()) != null) {
                    line = line.replace("\r", "");
                    if (line.isEmpty()) continue;
                    int sp = line.indexOf(' ');
                    String cmd = (sp < 0 ? line : line.substring(0, sp)).toUpperCase(Locale.US);
                    String arg = sp < 0 ? "" : line.substring(sp + 1);
                    try {
                        handle(cmd, arg);
                    } catch (Throwable e) {
                        log.log("[ftp " + ip + "] " + cmd + " failed: " + e);
                        reply(451, "Internal error");
                    }
                }
            } catch (IOException ignored) {
            } finally {
                close();
                clients.remove(this);
            }
        }

        void close() {
            closed = true;
            denyData();
            try { sock.close(); } catch (Exception ignored) { }
            sessions.remove(this);
        }

        synchronized void send(String line) {
            if (closed) return;
            try {
                out.write(line);
                out.write("\r\n");
                out.flush();
            } catch (IOException e) {
                close();
            }
        }

        synchronized void reply(int code, String text) {
            send(code + (text == null || text.isEmpty() ? "" : " " + text));
        }

        synchronized void multi(int code, String... lines) {
            if (closed) return;
            try {
                for (int i = 0; i < lines.length; i++) {
                    out.write(code + (i == lines.length - 1 ? " " : "-") + lines[i]);
                    out.write("\r\n");
                }
                out.flush();
            } catch (IOException e) {
                close();
            }
        }

        void handle(String cmd, String arg) throws IOException {
            switch (cmd) {
                case "USER":
                    pendingUser = arg.trim();
                    reply(331, "Password required");
                    return;
                case "PASS": {
                    ShareUser u = users.find(pendingUser);
                    if (u != null && u.verifyPassword(arg)) {
                        user = u;
                        vfs = router.forUser(u);
                        fails = 0;
                        SessionInfo si = new SessionInfo();
                        si.user = u.username;
                        si.ip = ip;
                        si.since = System.currentTimeMillis();
                        sessions.put(this, si);
                        log.log("[ftp " + ip + "] login: " + u.username);
                        reply(230, "Logged in");
                    } else {
                        fails++;
                        reply(530, "Login incorrect");
                        if (fails >= 5) close();
                    }
                    return;
                }
                case "QUIT":
                    reply(221, "Goodbye");
                    close();
                    return;
                case "SYST":
                    reply(215, "UNIX Type: L8");
                    return;
                case "FEAT":
                    multi(211, "Features:", " UTF8", " MLST type*;size*;modify*;perm*;", " MLSD",
                            " SIZE", " MDTM", " REST STREAM", " TVFS", " EPSV", " PASV", "End");
                    return;
                case "OPTS": case "NOOP": case "MODE": case "STRU": case "CLNT": case "TYPE":
                    reply(200, cmd.equals("TYPE") ? "Type set" : "OK");
                    return;
                default:
                    break;
            }
            if (user == null) {
                reply(530, "Log in first");
                return;
            }
            switch (cmd) {
                case "PWD": case "XPWD":
                    reply(257, "\"" + cwd.replace("\"", "\"\"") + "\"");
                    return;
                case "CWD": case "XCWD":
                    cmdCwd(arg);
                    return;
                case "CDUP": case "XCUP":
                    ActivityGate.folderUsed();
                    cwd = Vfs.parent(cwd);
                    reply(250, "Directory changed");
                    return;
                case "PASV": cmdPasv(false); return;
                case "EPSV": cmdPasv(true); return;
                case "LIST": cmdList(arg, false); return;
                case "NLST": cmdList(arg, true); return;
                case "MLSD": cmdMlsd(arg); return;
                case "MLST": cmdMlst(arg); return;
                case "SIZE": cmdSize(arg); return;
                case "MDTM": cmdMdtm(arg); return;
                case "REST":
                    rest = parseLong(arg);
                    reply(350, "Restarting at " + rest + ". Send RETR");
                    return;
                case "RETR": cmdRetr(arg); return;
                case "STOR": cmdStor(arg); return;
                case "DELE": cmdDelete(arg, false); return;
                case "RMD": case "XRMD": cmdDelete(arg, true); return;
                case "MKD": case "XMKD": cmdMkd(arg); return;
                case "RNFR": cmdRnfr(arg); return;
                case "RNTO": cmdRnto(arg); return;
                case "ABOR":
                    denyData();
                    reply(226, "Abort successful");
                    return;
                case "STAT":
                    multi(211, "TeleDrive FTP status:", " Connected: " + user.username, " CWD: " + cwd, "End");
                    return;
                case "APPE":
                    reply(502, "Appending is not supported");
                    return;
                case "AUTH":
                    reply(502, "TLS not supported");
                    return;
                default:
                    reply(502, "Command not implemented");
            }
        }

        String abs(String arg) {
        String a = arg == null ? "" : arg.replace('\\', '/').trim();
        a = pctDecode(a);
        if (a.isEmpty()) return cwd;
        if (a.startsWith("/")) return Vfs.norm(a);
        return Vfs.norm(cwd + "/" + a);
    }

    /** Decodes %XX sequences (some FTP clients URL-encode file names). Leaves plain names untouched. */
    static String pctDecode(String s) {
        if (s == null || s.indexOf('%') < 0) return s;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(s.length() + 8);
        StringBuilder plain = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int h = Character.digit(s.charAt(i + 1), 16);
                int l = Character.digit(s.charAt(i + 2), 16);
                if (h >= 0 && l >= 0) {
                    if (plain.length() > 0) {
                        byte[] pb = plain.toString().getBytes(StandardCharsets.UTF_8);
                        bos.write(pb, 0, pb.length);
                        plain.setLength(0);
                    }
                    bos.write((h << 4) | l);
                    i += 3;
                    continue;
                }
            }
            plain.append(c);
            i++;
        }
        if (plain.length() > 0) {
            byte[] pb = plain.toString().getBytes(StandardCharsets.UTF_8);
            bos.write(pb, 0, pb.length);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

        String listPath(String arg) {
            String a = arg == null ? "" : arg.trim();
            if (a.isEmpty()) return cwd;
            String last = null;
            for (String p : a.split("\\s+")) if (!p.isEmpty() && !p.startsWith("-")) last = p;
            return last == null ? cwd : abs(last);
        }

        void denyData() {
            ServerSocket ss = pasv;
            pasv = null;
            if (ss != null) { try { ss.close(); } catch (Exception ignored) { } }
        }

        void cmdPasv(boolean extended) throws IOException {
            denyData();
            ServerSocket ss = new ServerSocket();
            InetSocketAddress bind = new InetSocketAddress(bindHost, 0);
            ss.bind(bind, 4);
            pasv = ss;
            int p = ss.getLocalPort();
            if (extended) {
                reply(229, "Entering Extended Passive Mode (|||" + p + "|)");
            } else {
                String ip = sock.getLocalAddress().getHostAddress().replace("::ffff:", "");
                if (!ip.contains(".") || ip.equals("0.0.0.0")) ip = "127.0.0.1";
                String[] o = ip.split("\\.");
                reply(227, "Entering Passive Mode (" + o[0] + "," + o[1] + "," + o[2] + "," + o[3] + "," + (p >> 8) + "," + (p & 255) + ")");
            }
        }

        Socket acceptData() throws IOException {
            ServerSocket ss = pasv;
            pasv = null;
            if (ss == null) throw new IOException("use PASV or EPSV first");
            try {
                ss.setSoTimeout(30000);
                Socket d = ss.accept();
                d.setSoTimeout(60000);
                d.setTcpNoDelay(true);
                return d;
            } finally {
                try { ss.close(); } catch (Exception ignored) { }
            }
        }

        void cmdCwd(String arg) {
            ActivityGate.folderUsed();
            String p = abs(arg);
            try {
                Vfs.Entry st = vfs.stat(p);
                if (!st.dir) { reply(550, "Not a folder"); return; }
                cwd = p;
                reply(250, "Directory changed");
            } catch (Vfs.Denied d) {
                reply(550, "Permission denied");
            } catch (IOException e) {
                reply(550, "Not a folder");
            }
        }

        void sortEntries(List<Vfs.Entry> list) {
            Collections.sort(list, new Comparator<Vfs.Entry>() {
                public int compare(Vfs.Entry a, Vfs.Entry b) {
                    if (a.dir != b.dir) return a.dir ? -1 : 1;
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
        }

        void cmdList(String arg, boolean namesOnly) throws IOException {
            ActivityGate.folderUsed();
            String dir = listPath(arg);
            List<Vfs.Entry> entries;
            try {
                entries = vfs.list(dir);
            } catch (IOException e) {
                reply(550, "Not found");
                return;
            }
            sortEntries(entries);
            if (pasv == null) { reply(425, "Cannot open data connection"); return; }
            reply(150, "Here comes the directory listing");
            Socket d;
            try {
                d = acceptData();
            } catch (IOException e) {
                reply(426, "Cannot open data connection");
                return;
            }
            try {
                StringBuilder sb = new StringBuilder();
                for (Vfs.Entry e : entries) {
                    if (namesOnly) sb.append(e.name).append("\r\n");
                    else sb.append(listLine(e)).append("\r\n");
                }
                OutputStream os = d.getOutputStream();
                os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException e) {
                reply(426, "Transfer failed");
                return;
            } finally {
                try { d.close(); } catch (Exception ignored) { }
            }
            reply(226, "Directory send OK");
        }

        String listLine(Vfs.Entry e) {
            String perm = e.dir ? "drwxr-xr-x" : "-rw-r--r--";
            String size = String.format(Locale.US, "%12d", e.dir ? 0 : e.size);
            SimpleDateFormat f = new SimpleDateFormat("MMM dd HH:mm", Locale.US);
            f.setTimeZone(TimeZone.getDefault());
            return perm + "   1 teledrive teledrive " + size + " " + f.format(new Date(e.mtime > 0 ? e.mtime : System.currentTimeMillis())) + " " + e.name;
        }

        void cmdMlsd(String arg) throws IOException {
            ActivityGate.folderUsed();
            String dir = listPath(arg);
            List<Vfs.Entry> entries;
            try {
                entries = vfs.list(dir);
            } catch (IOException e) {
                reply(550, "Not found");
                return;
            }
            sortEntries(entries);
            if (pasv == null) { reply(425, "Cannot open data connection"); return; }
            reply(150, "Listing");
            Socket d;
            try {
                d = acceptData();
            } catch (IOException e) {
                reply(426, "Cannot open data connection");
                return;
            }
            try {
                String perm = vfs.isReadOnly() ? "el" : "adfrw";
                StringBuilder sb = new StringBuilder();
                for (Vfs.Entry e : entries) {
                    if (e.dir) {
                        sb.append("type=dir;modify=").append(mlsdTime(e.mtime)).append(";perm=").append(perm).append("; ").append(e.name).append("\r\n");
                    } else {
                        sb.append("type=file;size=").append(e.size).append(";modify=").append(mlsdTime(e.mtime)).append(";perm=").append(perm).append("; ").append(e.name).append("\r\n");
                    }
                }
                OutputStream os = d.getOutputStream();
                os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException e) {
                reply(426, "Transfer failed");
                return;
            } finally {
                try { d.close(); } catch (Exception ignored) { }
            }
            reply(226, "Directory send OK");
        }

        void cmdMlst(String arg) {
            ActivityGate.folderUsed();
            String p = abs(arg);
            try {
                Vfs.Entry st = vfs.stat(p);
                String perm = vfs.isReadOnly() ? "el" : "adfrw";
                String facts = st.dir
                        ? "type=dir;modify=" + mlsdTime(st.mtime) + ";perm=" + perm + ";"
                        : "type=file;size=" + st.size + ";modify=" + mlsdTime(st.mtime) + ";perm=" + perm + ";";
                multi(250, "Listing " + p, " " + facts + " " + p, "End");
            } catch (IOException e) {
                reply(550, "Not found");
            }
        }

        void cmdSize(String arg) {
            ActivityGate.folderUsed();
            try {
                Vfs.Entry st = vfs.stat(abs(arg));
                if (st.dir) { reply(550, "Not a file"); return; }
                reply(213, String.valueOf(st.size));
            } catch (IOException e) {
                reply(550, "Not a file");
            }
        }

        void cmdMdtm(String arg) {
            ActivityGate.folderUsed();
            try {
                Vfs.Entry st = vfs.stat(abs(arg));
                if (st.dir) { reply(550, "Not a file"); return; }
                reply(213, mlsdTime(st.mtime));
            } catch (IOException e) {
                reply(550, "Not found");
            }
        }

        void cmdRetr(String arg) throws IOException {
            try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                String p = abs(arg);
                Vfs.Entry st;
                try {
                    st = vfs.stat(p);
                } catch (IOException e) {
                    reply(550, "File not found");
                    return;
                }
                if (st.dir) { reply(550, "File not found"); return; }
                long off = rest;
                rest = 0;
                if (pasv == null) { reply(425, "Cannot open data connection"); return; }
                InputStream src;
                try {
                    src = vfs.openRead(p, off);
                } catch (Vfs.Denied d) {
                    reply(550, "Permission denied");
                    return;
                } catch (IOException e) {
                    reply(550, "File not found");
                    return;
                }
                reply(150, "Opening data connection");
                Socket d = null;
                try {
                    d = acceptData();
                    OutputStream os = d.getOutputStream();
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = src.read(buf)) > 0) {
                        lease.touch();
                        os.write(buf, 0, n);
                    }
                    os.flush();
                } catch (IOException e) {
                    reply(426, "Transfer failed");
                    return;
                } finally {
                    try { src.close(); } catch (Exception ignored) { }
                    if (d != null) try { d.close(); } catch (Exception ignored) { }
                }
                reply(226, "Transfer complete");
            }
        }

        void cmdStor(String arg) throws IOException {
            try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                String p = abs(arg);
                if (p.equals("/")) { reply(550, "Invalid name"); return; }
                if (rest != 0) { rest = 0; reply(502, "Resuming uploads is not supported"); return; }
                if (vfs.isReadOnly()) { reply(550, "Read-only account"); return; }
                if (pasv == null) { reply(425, "Cannot open data connection"); return; }
                File tmp = File.createTempFile("ftp-up-", ".tmp", tempDir);
                reply(150, "Ok to send data");
                try {
                    Socket d;
                    try {
                        d = acceptData();
                    } catch (IOException e) {
                        tmp.delete();
                        reply(426, "Cannot open data connection");
                        return;
                    }
                    try (InputStream is = d.getInputStream(); OutputStream os = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            lease.touch();
                            os.write(buf, 0, n);
                        }
                        os.flush();
                    } finally {
                        try { d.close(); } catch (Exception ignored) { }
                    }
                } catch (IOException e) {
                    tmp.delete();
                    reply(426, "Transfer failed");
                    return;
                }
                try {
                    vfs.put(p, tmp);
                    reply(226, "Transfer complete");
                } catch (Vfs.Denied d) {
                    reply(550, "Permission denied");
                } catch (IOException e) {
                    log.log("[ftp " + ip + "] upload failed: " + e.getMessage());
                    reply(550, "Could not store file");
                } finally {
                    tmp.delete();
                }
            }
        }

        void cmdDelete(String arg, boolean isDir) {
            ActivityGate.folderUsed();
            String p = abs(arg);
            try {
                Vfs.Entry st = vfs.stat(p);
                if (Vfs.norm(p).equals("/")) { reply(550, "Cannot delete the root"); return; }
                // Be lenient: some clients send DELE for folders too.
                vfs.delete(p);
                reply(250, st.dir ? "Folder deleted" : "Deleted");
            } catch (Vfs.Denied d) {
                reply(550, "Permission denied");
            } catch (Vfs.NotFound nf) {
                reply(550, "Not found");
            } catch (IOException e) {
                log.log("[ftp " + ip + "] delete " + p + " failed: " + e.getMessage());
                reply(550, "Could not delete: " + e.getMessage());
            }
        }

        void cmdMkd(String arg) {
            ActivityGate.folderUsed();
            String p = abs(arg);
            try {
                vfs.mkdir(p);
                reply(257, "\"" + p + "\" created");
            } catch (Vfs.Denied d) {
                reply(550, "Permission denied");
            } catch (IOException e) {
                reply(550, "Could not create the folder");
            }
        }

        void cmdRnfr(String arg) {
            ActivityGate.folderUsed();
            String p = abs(arg);
            try {
                vfs.stat(p);
                renameFrom = p;
                reply(350, "Ready for RNTO");
            } catch (IOException e) {
                reply(550, "Not found");
            }
        }

        void cmdRnto(String arg) {
            ActivityGate.folderUsed();
            if (renameFrom == null) { reply(503, "Send RNFR first"); return; }
            String from = renameFrom;
            renameFrom = null;
            String to = abs(arg);
            try {
                vfs.rename(from, to);
                reply(250, "Renamed");
            } catch (Vfs.Denied d) {
                reply(550, "Permission denied");
            } catch (IOException e) {
                reply(550, "Rename failed");
            }
        }
    }

    private static String mlsdTime(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms > 0 ? ms : System.currentTimeMillis()));
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }
}
