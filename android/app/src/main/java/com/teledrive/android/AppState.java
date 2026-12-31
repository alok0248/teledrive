package com.teledrive.android;

import android.content.Context;

import com.teledrive.android.core.FtpServerCore;
import com.teledrive.android.core.S3ServerCore;
import com.teledrive.android.core.SmbServerCore;
import com.teledrive.android.core.VfsRouter;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Process-wide state shared by the service, the DocumentsProvider and the UI. */
public class AppState {

    public static class SessionRow {
        public String protocol, user, ip;
        public long since;
    }

    public static class Peer {
        public String name = "";
        public String host = "";
        public int ftpPort, smbPort;
        public long seen;
    }

    public interface Listener {
        void onStateChanged();
    }

    public static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    public static final List<String> logs = Collections.synchronizedList(new ArrayList<String>());
    public static final Map<String, Peer> peers = Collections.synchronizedMap(new LinkedHashMap<String, Peer>());

    public static volatile Config config;
    public static volatile boolean serviceRunning;
    public static volatile boolean ftpRunning, smbRunning, s3Running;
    public static volatile int ftpPort, smbPort, s3Port;
    public static volatile String ftpError = "", smbError = "", s3Error = "", serviceError = "";
    public static volatile FtpServerCore ftpServer;
    public static volatile SmbServerCore smbServer;
    public static volatile S3ServerCore s3Server;
    public static volatile VfsRouter router;
    public static volatile boolean discoveryRunning;

    public static void init(Context ctx) {
        if (config == null) config = Config.load(ctx);
    }

    public static Config cfg(Context ctx) {
        if (config == null) config = Config.load(ctx);
        return config;
    }

    public static void save(Context ctx) {
        Config c = config;
        if (c != null) c.save(ctx);
    }

    public static void addLog(String s) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s;
        logs.add(line);
        while (logs.size() > 250) logs.remove(0);
        notifyState();
    }

    public static List<SessionRow> sessions() {
        List<SessionRow> out = new ArrayList<>();
        FtpServerCore f = ftpServer;
        if (f != null) {
            for (FtpServerCore.SessionInfo s : f.sessions()) {
                SessionRow r = new SessionRow();
                r.protocol = "FTP";
                r.user = s.user;
                r.ip = s.ip;
                r.since = s.since;
                out.add(r);
            }
        }
        SmbServerCore m = smbServer;
        if (m != null) {
            for (SmbServerCore.SessionInfo s : m.sessions()) {
                SessionRow r = new SessionRow();
                r.protocol = "SMB";
                r.user = s.user;
                r.ip = s.ip;
                r.since = s.since;
                out.add(r);
            }
        }
        return out;
    }

    public static void notifyState() {
        for (Listener l : listeners) {
            try { l.onStateChanged(); } catch (Exception ignored) { }
        }
    }

    public static void setPeers(List<Peer> list) {
        peers.clear();
        if (list != null) for (Peer p : list) peers.put(p.name + "@" + p.host, p);
        notifyState();
    }
}
