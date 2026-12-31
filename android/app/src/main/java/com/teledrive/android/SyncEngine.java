package com.teledrive.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

import com.teledrive.android.core.ActivityGate;
import com.teledrive.android.core.TelegramVfs;
import com.teledrive.android.core.TgApi;
import com.teledrive.android.core.UploadThrottle;
import com.teledrive.android.core.Vfs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Continuous backup & sync between local folders and the Telegram drive.
 *
 * Each configured {@link Config.BackupFolder} has a storage policy:
 *  - "both": two-way sync (local changes are uploaded, Telegram changes are downloaded, deletions
 *    are mirrored, simultaneous edits become a conflict the user resolves).
 *  - "telegram": store only on Telegram (upload, then remove the local copy).
 *  - "local": store only on the phone (download from Telegram, then remove the Telegram copy).
 *
 * Snapshots (last synced local/remote size + mtime per file) and pending conflicts are persisted
 * in sync_state.json. Scans run every 30 s while the screen is on and every 3 minutes while it is
 * off to keep battery impact low.
 */
public class SyncEngine {

    public static final String LOG_TAG = "TeleDriveSync";
    private static final String STATE_FILE = "sync_state.json";
    private static final String NOTIF_CHANNEL = "teledrive_sync";
    private static final int NOTIF_ID = 2002;

    public static final int UP = 1, DOWN = 2, DEL = 3, CONF = 4, NONE = 0;

    public static class Conflict {
        public String id, backupId, relPath, backupLabel;
        public long detectedAt, localSize, remoteSize;
        public boolean localExists, remoteExists;
    }

    private static class Snap {
        long ls, lm, rs, rm;
    }

    private static class RemoteEntry {
        Vfs.Entry e;
        RemoteEntry(Vfs.Entry e) { this.e = e; }
    }

    /** Thrown when sync yields because a user is playing/downloading/browsing. */
    private static class HoldException extends IOException {
        HoldException() { super("Waiting for device to be idle"); }
    }

    private static Context appCtx;
    private static boolean initialized;
    private static boolean started;
    private static volatile boolean stopRequested;
    private static volatile boolean syncRequested = true;
    private static volatile long lastScanAt;
    private static volatile String engineState = "idle";
    private static final Map<String, String> folderStatus = new HashMap<>();
    private static final Map<String, Long> folderScannedAt = new HashMap<>();
    private static final List<Conflict> conflicts = new ArrayList<>();
    private static final Map<String, Map<String, Snap>> snaps = new HashMap<>();
    private static final Object LOCK = new Object();
    private static final Object SYNC_LOCK = new Object();
    private static Thread worker;

    // ---------- lifecycle ----------

    public static void init(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            Context app = ctx.getApplicationContext();
            boolean first = !initialized || appCtx != app;
            appCtx = app;
            if (first) {
                snaps.clear();
                conflicts.clear();
                folderStatus.clear();
                folderScannedAt.clear();
                loadStateLocked();
                initialized = true;
            }
            ensureChannel(app);
        }
    }

    public static void start(Context ctx) {
        init(ctx);
        synchronized (LOCK) {
            if (started) { syncRequested = true; return; }
            started = true;
            stopRequested = false;
            syncRequested = true;
            worker = new Thread(SyncEngine::loop, "teledrive-sync");
            worker.setDaemon(true);
            worker.start();
        }
        log("SYNC: engine started");
    }

    public static void stop() {
        synchronized (LOCK) {
            stopRequested = true;
            started = false;
            if (worker != null) worker.interrupt();
            worker = null;
        }
    }

    public static void requestSync() {
        syncRequested = true;
        if (worker != null) worker.interrupt();
    }

    public static void onNetworkAvailable() {
        log("SYNC: network available, requesting sync");
        syncRequested = true;
        if (worker != null) worker.interrupt();
    }

    public static boolean isRunning() {
        synchronized (LOCK) { return started; }
    }

    public static String summary() {
        synchronized (LOCK) {
            if (!started) return "stopped";
            String s = engineState == null ? "idle" : engineState;
            if (!conflicts.isEmpty()) s += " · " + conflicts.size() + " conflict(s)";
            return s;
        }
    }

    public static String statusOf(String backupId) {
        synchronized (LOCK) {
            String s = folderStatus.get(backupId);
            return s == null ? "Not synced yet" : s;
        }
    }

    public static long lastScanOf(String backupId) {
        synchronized (LOCK) {
            Long l = folderScannedAt.get(backupId);
            return l == null ? 0 : l;
        }
    }

    public static long lastScanAt() {
        return lastScanAt;
    }

    public static List<Conflict> conflicts() {
        List<Conflict> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Conflict c : conflicts) {
                Conflict x = new Conflict();
                x.id = c.id;
                x.backupId = c.backupId;
                x.relPath = c.relPath;
                x.backupLabel = c.backupLabel;
                x.detectedAt = c.detectedAt;
                x.localSize = c.localSize;
                x.remoteSize = c.remoteSize;
                x.localExists = c.localExists;
                x.remoteExists = c.remoteExists;
                out.add(x);
            }
        }
        return out;
    }

    public static int conflictCount() {
        synchronized (LOCK) { return conflicts.size(); }
    }

    // ---------- scan loop ----------

    private static void loop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
        UploadThrottle.setBackground(true);
        while (!stopRequested) {
            try {
                Config cfg = Config.load(appCtx);
                boolean interactive = isInteractive(appCtx);
                long interval = interactive ? 30_000L : 180_000L;
                boolean hasWork = hasEnabledBackups(cfg);
                long now = System.currentTimeMillis();
                if (hasWork && ActivityGate.isUserActive()) {
                    // Yield completely to playback/downloads; resume as soon as the device is idle.
                    syncRequested = true;
                    boolean changed = false;
                    synchronized (LOCK) {
                        if (!"paused (device in use)".equals(engineState)) {
                            engineState = "paused (device in use)";
                            changed = true;
                        }
                    }
                    if (changed) AppState.notifyState();
                } else if (syncRequested || (hasWork && now - lastScanAt >= interval)) {
                    syncRequested = false;
                    if (!hasWork) {
                        synchronized (LOCK) {
                            engineState = "idle";
                            folderStatus.clear();
                            folderScannedAt.clear();
                        }
                    } else {
                        runScan(cfg);
                    }
                    lastScanAt = System.currentTimeMillis();
                }
            } catch (Throwable t) {
                log("SYNC: scan crashed: " + t);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                // woken by requestSync/stop
            }
        }
    }

    private static boolean hasEnabledBackups(Config cfg) {
        for (Config.BackupFolder b : cfg.backups) if (b.enabled) return true;
        return false;
    }

    private static void runScan(Config cfg) {
        List<Config.BackupFolder> list = new ArrayList<>();
        for (Config.BackupFolder b : cfg.backups) if (b.enabled) list.add(b);
        if (list.isEmpty()) return;
        synchronized (SYNC_LOCK) {
            synchronized (LOCK) { engineState = "scanning"; }
            AppState.notifyState();
            if (!UploadQueue.isNetworkAvailable(appCtx)) {
                synchronized (LOCK) {
                    engineState = "waiting for network";
                    for (Config.BackupFolder b : list) folderStatus.put(b.id, "Waiting for network");
                }
                return;
            }
            boolean anyLinked = false;
            for (Config.TgAccount a : cfg.tgAccounts) {
                if (MountRegistry.telegram(appCtx, a) != null) { anyLinked = true; break; }
            }
            if (!anyLinked) {
                synchronized (LOCK) {
                    engineState = "Telegram account not linked";
                    for (Config.BackupFolder b : list) folderStatus.put(b.id, "Telegram account not linked");
                }
                return;
            }
            boolean interrupted = false;
            for (Config.BackupFolder b : list) {
                if (stopRequested) break;
                if (ActivityGate.isUserActive()) {
                    interrupted = true;
                    syncRequested = true;
                    synchronized (LOCK) { folderStatus.put(b.id, "Paused — device in use"); }
                    break;
                }
                TelegramVfs tg = telegramForBackup(appCtx, cfg, b);
                if (tg == null) {
                    synchronized (LOCK) {
                        folderStatus.put(b.id, "Telegram account not linked");
                        folderScannedAt.put(b.id, System.currentTimeMillis());
                    }
                    continue;
                }
                try {
                    tg.invalidate(); // always compare against the latest drive index
                } catch (Exception ignored) { }
                try {
                    String st = syncOne(tg, b);
                    synchronized (LOCK) {
                        folderStatus.put(b.id, st);
                        folderScannedAt.put(b.id, System.currentTimeMillis());
                    }
                } catch (HoldException he) {
                    interrupted = true;
                    syncRequested = true;
                    synchronized (LOCK) {
                        folderStatus.put(b.id, "Paused — device in use");
                        folderScannedAt.put(b.id, System.currentTimeMillis());
                    }
                    log("SYNC: paused — device is in use (playing/downloading/browsing)");
                    break;
                } catch (TgApi.SessionExpired se) {
                    synchronized (LOCK) {
                        engineState = "Telegram session expired";
                        folderStatus.put(b.id, "Telegram session expired — link the account again in Settings");
                    }
                    AppState.notifyState();
                    return;
                } catch (Exception e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    synchronized (LOCK) {
                        folderStatus.put(b.id, "Error: " + m);
                        folderScannedAt.put(b.id, System.currentTimeMillis());
                    }
                    log("SYNC: scan of " + b.localPath + " failed: " + m);
                }
            }
            synchronized (LOCK) { engineState = interrupted ? "paused (device in use)" : "idle"; }
            AppState.notifyState();
        }
    }

    /** Resolves the Telegram account drive a backup folder is bound to (default: first linked). */
    private static TelegramVfs telegramForBackup(Context ctx, Config cfg, Config.BackupFolder b) {
        Config.TgAccount acc = null;
        if (b != null && b.accountId != null && !b.accountId.isEmpty()) acc = cfg.tgAccountById(b.accountId);
        if (acc == null) {
            for (Config.TgAccount a : cfg.tgAccounts) {
                if (MountRegistry.telegram(ctx, a) != null) { acc = a; break; }
            }
        }
        Vfs vfs = acc == null ? MountRegistry.telegram(ctx) : MountRegistry.telegram(ctx, acc);
        return vfs instanceof TelegramVfs ? (TelegramVfs) vfs : null;
    }

    private static String syncOne(TelegramVfs tg, Config.BackupFolder b) throws IOException {
        if (ActivityGate.isUserActive()) throw new HoldException();
        File localRoot = new File(b.localPath);
        if (!localRoot.isDirectory()) return "Local folder missing: " + b.localPath;
        String policy = normalizePolicy(b.policy);
        String remoteRoot = remoteRootOf(b, localRoot);
        Map<String, Snap> sm;
        synchronized (LOCK) {
            Map<String, Snap> old = snaps.get(b.id);
            sm = old == null ? new LinkedHashMap<String, Snap>() : new LinkedHashMap<>(old);
        }
        Map<String, File> local = new LinkedHashMap<>();
        walkLocal(localRoot, "", local, 0);
        if (ActivityGate.isUserActive()) throw new HoldException();
        Map<String, RemoteEntry> remote = new LinkedHashMap<>();
        boolean exists;
        try {
            Vfs.Entry re = tg.stat(remoteRoot);
            exists = re.dir;
            if (!exists) return "Telegram path is a file: " + remoteRoot;
        } catch (Vfs.NotFound nf) {
            exists = false;
        }
        if (!exists && !"local".equals(policy)) {
            tg.ensureDir(remoteRoot);
            exists = true;
        }
        if (exists) walkRemote(tg, remoteRoot, "", remote, 0);

        Set<String> blocked = new HashSet<>();
        synchronized (LOCK) {
            for (Conflict c : conflicts) if (c.backupId.equals(b.id)) blocked.add(c.relPath);
        }
        Set<String> keys = new TreeSet<>();
        keys.addAll(local.keySet());
        keys.addAll(remote.keySet());
        keys.addAll(sm.keySet());
        int up = 0, down = 0, del = 0, conf = 0;
        for (String rel : keys) {
            if (stopRequested) break;
            if (ActivityGate.isUserActive()) throw new HoldException();
            if (blocked.contains(rel)) continue;
            File lf = local.get(rel);
            RemoteEntry re = remote.get(rel);
            Snap s = sm.get(rel);
            try {
                int r = processPath(tg, b, policy, localRoot, remoteRoot, rel, lf, re, s, sm);
                if (r == UP) up++;
                else if (r == DOWN) down++;
                else if (r == DEL) del++;
                else if (r == CONF) conf++;
                if (r != NONE) {
                    synchronized (LOCK) { snaps.put(b.id, new LinkedHashMap<>(sm)); }
                    AppState.notifyState();
                }
            } catch (HoldException he) {
                synchronized (LOCK) { snaps.put(b.id, new LinkedHashMap<>(sm)); }
                throw he;
            } catch (TgApi.SessionExpired se) {
                synchronized (LOCK) { snaps.put(b.id, new LinkedHashMap<>(sm)); }
                throw se;
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                log("SYNC: " + rel + ": " + m);
            }
        }
        synchronized (LOCK) { snaps.put(b.id, new LinkedHashMap<>(sm)); }
        saveState();
        StringBuilder sb = new StringBuilder("Synced · ").append(local.size()).append(" local, ").append(remote.size()).append(" on Telegram");
        if (up + down + del > 0) sb.append(" · last scan: ↑").append(up).append(" ↓").append(down).append(" ✕").append(del);
        if (conf > 0) sb.append(" · ").append(conf).append(" conflict(s)");
        if (up + down + del + conf > 0) {
            log("SYNC: " + b.localPath + " <-> " + remoteRoot + ": uploaded " + up + ", downloaded " + down
                    + ", deleted " + del + ", conflicts " + conf);
        }
        return sb.toString();
    }

    private static int processPath(TelegramVfs tg, Config.BackupFolder b, String policy, File localRoot, String remoteRoot,
                                   String rel, File lf, RemoteEntry re, Snap s, Map<String, Snap> sm) throws IOException {
        boolean hasL = lf != null && lf.isFile();
        boolean hasR = re != null;
        long lsz = hasL ? lf.length() : 0, lmt = hasL ? lf.lastModified() : 0;
        long rsz = hasR ? re.e.size : 0, rmt = hasR ? re.e.mtime : 0;
        File localPath = new File(localRoot, rel);
        String remotePath = Vfs.join(remoteRoot, rel);

        if ("telegram".equals(policy)) {
            // Upload to Telegram only; the phone copy is removed after a verified upload.
            if (hasL) {
                if (lsz <= 0) { log("SYNC: skipping empty file " + localPath); return NONE; }
                boolean inSync = s != null && hasR && s.ls == lsz && s.lm == lmt && s.rs == rsz && s.rm == rmt;
                if (inSync) { lf.delete(); return NONE; }
                uploadFile(tg, remoteRoot, rel, lf);
                Vfs.Entry after = tg.stat(remotePath);
                boolean removed = lf.delete();
                Snap ns = new Snap();
                ns.rs = after.size;
                ns.rm = after.mtime;
                sm.put(rel, ns);
                log("SYNC: uploaded " + rel + " -> " + remotePath + " (" + lsz + " bytes)" + (removed ? ", local copy removed" : ", local copy kept (could not delete)"));
                return UP;
            }
            if (hasR) {
                Snap ns = new Snap();
                ns.rs = rsz;
                ns.rm = rmt;
                if (s == null || s.rs != rsz || s.rm != rmt || s.ls != 0) sm.put(rel, ns);
                return NONE;
            }
            sm.remove(rel);
            return NONE;
        }

        if ("local".equals(policy)) {
            // Download from Telegram only; the Telegram copy is removed after a verified download.
            if (hasR) {
                if (rsz <= 0 && !hasL) { log("SYNC: skipping empty remote file " + remotePath); return NONE; }
                if (hasL) {
                    if (s == null) { addConflict(b, rel, lf, re); return CONF; }
                    boolean lc = s.ls != lsz || s.lm != lmt;
                    boolean rc = s.rs != rsz || s.rm != rmt;
                    if (lc && rc) { addConflict(b, rel, lf, re); return CONF; }
                    if (rc && !lc) {
                        downloadFile(tg, remotePath, localPath, re.e);
                        try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy of " + rel + ": " + e.getMessage()); }
                        Snap ns = new Snap();
                        ns.ls = localPath.length();
                        ns.lm = localPath.lastModified();
                        sm.put(rel, ns);
                        log("SYNC: downloaded " + rel + " <- " + remotePath + " (" + rsz + " bytes), kept only on this phone");
                        return DOWN;
                    }
                    try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy of " + rel + ": " + e.getMessage()); }
                    Snap ns = new Snap();
                    ns.ls = lsz;
                    ns.lm = lmt;
                    sm.put(rel, ns);
                    log("SYNC: kept local " + rel + ", removed the Telegram copy");
                    return DEL;
                }
                if (rsz > 0) downloadFile(tg, remotePath, localPath, re.e);
                try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy of " + rel + ": " + e.getMessage()); }
                Snap ns = new Snap();
                ns.ls = localPath.length();
                ns.lm = localPath.lastModified();
                sm.put(rel, ns);
                log("SYNC: downloaded " + rel + " <- " + remotePath + " (" + rsz + " bytes), kept only on this phone");
                return DOWN;
            }
            return NONE; // nothing remote: local files stay on the phone
        }

        // "both": two-way sync
        if (hasL && hasR) {
            if (lsz <= 0) { log("SYNC: skipping empty file " + localPath + " (Telegram does not store 0-byte files)"); return NONE; }
            if (s == null) {
                if (lsz == rsz && sha256Local(localPath).equals(sha256Remote(tg, remotePath))) {
                    Snap ns = new Snap();
                    ns.ls = lsz; ns.lm = lmt; ns.rs = rsz; ns.rm = rmt;
                    sm.put(rel, ns);
                    return NONE;
                }
                addConflict(b, rel, lf, re);
                return CONF;
            }
            boolean lc = s.ls != lsz || s.lm != lmt;
            boolean rc = s.rs != rsz || s.rm != rmt;
            if (!lc && !rc) return NONE;
            if (lc && !rc) {
                uploadFile(tg, remoteRoot, rel, lf);
                Vfs.Entry after = tg.stat(remotePath);
                Snap ns = new Snap();
                ns.ls = lsz; ns.lm = lmt; ns.rs = after.size; ns.rm = after.mtime;
                sm.put(rel, ns);
                log("SYNC: uploaded " + rel + " -> " + remotePath + " (" + lsz + " bytes)");
                return UP;
            }
            if (!lc && rc) {
                downloadFile(tg, remotePath, localPath, re.e);
                Snap ns = new Snap();
                ns.ls = localPath.length(); ns.lm = localPath.lastModified(); ns.rs = rsz; ns.rm = rmt;
                sm.put(rel, ns);
                log("SYNC: downloaded " + rel + " <- " + remotePath + " (" + rsz + " bytes)");
                return DOWN;
            }
            if (lsz == rsz && sha256Local(localPath).equals(sha256Remote(tg, remotePath))) {
                Snap ns = new Snap();
                ns.ls = lsz; ns.lm = lmt; ns.rs = rsz; ns.rm = rmt;
                sm.put(rel, ns);
                log("SYNC: " + rel + " changed on both sides but the content is identical");
                return NONE;
            }
            addConflict(b, rel, lf, re);
            return CONF;
        }
        if (hasL) {
            if (s == null) {
                if (lsz <= 0) { log("SYNC: skipping empty file " + localPath); return NONE; }
                uploadFile(tg, remoteRoot, rel, lf);
                Vfs.Entry after = tg.stat(remotePath);
                Snap ns = new Snap();
                ns.ls = lsz; ns.lm = lmt; ns.rs = after.size; ns.rm = after.mtime;
                sm.put(rel, ns);
                log("SYNC: uploaded new file " + rel + " -> " + remotePath + " (" + lsz + " bytes)");
                return UP;
            }
            boolean lc = s.ls != lsz || s.lm != lmt;
            if (lc) {
                // deleted on Telegram but modified on the phone
                addConflict(b, rel, lf, null);
                return CONF;
            }
            if (lf.delete()) {
                sm.remove(rel);
                log("SYNC: removed local " + rel + " (deleted on Telegram)");
                return DEL;
            }
            return NONE;
        }
        if (hasR) {
            if (s == null) {
                if (rsz > 0) {
                    downloadFile(tg, remotePath, localPath, re.e);
                    Snap ns = new Snap();
                    ns.ls = localPath.length(); ns.lm = localPath.lastModified(); ns.rs = rsz; ns.rm = rmt;
                    sm.put(rel, ns);
                    log("SYNC: downloaded new file " + rel + " <- " + remotePath + " (" + rsz + " bytes)");
                    return DOWN;
                }
                return NONE;
            }
            boolean rc = s.rs != rsz || s.rm != rmt;
            if (rc) {
                // deleted on the phone but modified on Telegram
                addConflict(b, rel, null, re);
                return CONF;
            }
            try {
                tg.delete(remotePath);
                sm.remove(rel);
                log("SYNC: removed Telegram copy of " + rel + " (deleted on the phone)");
                return DEL;
            } catch (Exception e) {
                log("SYNC: could not delete " + remotePath + ": " + e.getMessage());
                return NONE;
            }
        }
        sm.remove(rel);
        return NONE;
    }

    // ---------- helpers ----------

    public static String normalizePolicy(String p) {
        String s = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
        if ("telegram".equals(s) || "local".equals(s)) return s;
        return "both";
    }

    public static String remoteRootOf(Config.BackupFolder b, File localRoot) {
        String r = b == null || b.remotePath == null ? "" : b.remotePath.trim();
        if (r.isEmpty()) r = "/Sync/" + localRoot.getName();
        String n = Vfs.norm(r);
        if (n.equals("/")) n = "/Sync/" + localRoot.getName();
        return n;
    }

    private static void walkLocal(File dir, String prefix, Map<String, File> out, int depth) {
        if (depth > 24) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            String name = f.getName();
            if (name.startsWith(".") || name.endsWith(".td-part")) continue;
            String rel = prefix.isEmpty() ? name : prefix + "/" + name;
            if (f.isDirectory()) walkLocal(f, rel, out, depth + 1);
            else if (f.isFile()) out.put(rel, f);
        }
    }

    private static void walkRemote(TelegramVfs tg, String root, String prefix, Map<String, RemoteEntry> out, int depth) throws IOException {
        if (depth > 24) return;
        if (ActivityGate.isUserActive()) throw new HoldException();
        List<Vfs.Entry> list = tg.list(prefix.isEmpty() ? root : Vfs.join(root, prefix));
        for (Vfs.Entry e : list) {
            if (ActivityGate.isUserActive()) throw new HoldException();
            String rel = prefix.isEmpty() ? e.name : prefix + "/" + e.name;
            if (e.dir) walkRemote(tg, root, rel, out, depth + 1);
            else out.put(rel, new RemoteEntry(e));
        }
    }

    private static void uploadFile(TelegramVfs tg, String remoteRoot, String rel, File src) throws IOException {
        if (ActivityGate.isUserActive()) throw new HoldException();
        String remotePath = Vfs.join(remoteRoot, rel);
        tg.ensureDir(Vfs.parent(remotePath));
        tg.put(remotePath, src);
    }

    private static void downloadFile(TelegramVfs tg, String remotePath, File dst, Vfs.Entry remote) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, "." + dst.getName() + ".td-part");
        try (InputStream in = tg.openRead(remotePath, 0); OutputStream os = new FileOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (ActivityGate.isUserActive()) throw new HoldException();
                os.write(buf, 0, n);
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        if (dst.exists() && !dst.delete()) {
            tmp.delete();
            throw new IOException("Cannot replace " + dst);
        }
        if (!tmp.renameTo(dst)) {
            try (InputStream in = new FileInputStream(tmp); OutputStream os = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            tmp.delete();
        }
        if (remote != null && remote.mtime > 0) dst.setLastModified(remote.mtime);
    }

    private static String sha256Local(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return sha256(in);
        }
    }

    private static String sha256Remote(TelegramVfs tg, String path) throws IOException {
        try (InputStream in = tg.openRead(path, 0)) {
            return sha256(in);
        }
    }

    private static String sha256(InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            return sb.toString();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static File conflictCopyFile(File localRoot, String rel) {
        File orig = new File(localRoot, rel);
        String name = orig.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String stamp = new SimpleDateFormat("yyyy-MM-dd HHmmss", Locale.US).format(new Date());
        File dir = orig.getParentFile();
        File f = new File(dir, base + " (conflict copy " + stamp + ")" + ext);
        int i = 2;
        while (f.exists()) f = new File(dir, base + " (conflict copy " + stamp + " " + (i++) + ")" + ext);
        return f;
    }

    // ---------- conflicts ----------

    private static void addConflict(Config.BackupFolder b, String rel, File lf, RemoteEntry re) {
        Conflict c = new Conflict();
        synchronized (LOCK) {
            for (Conflict x : conflicts) {
                if (x.backupId.equals(b.id) && x.relPath.equals(rel)) return;
            }
            c.id = UUID.randomUUID().toString();
            c.backupId = b.id;
            c.backupLabel = b.localPath;
            c.relPath = rel;
            c.detectedAt = System.currentTimeMillis();
            c.localExists = lf != null && lf.isFile();
            c.remoteExists = re != null;
            c.localSize = c.localExists ? lf.length() : 0;
            c.remoteSize = re != null ? re.e.size : 0;
            conflicts.add(c);
        }
        saveState();
        log("SYNC: CONFLICT " + rel + " in " + b.localPath
                + " — the file changed on the phone and on Telegram. Resolve it in Settings > Telegram backup & sync (keep local, keep Telegram or keep both).");
        notifyConflict(b, c);
        AppState.notifyState();
    }

    public static void resolveConflict(final String id, final String choice) {
        final Context ctx = appCtx;
        if (ctx == null) return;
        Thread t = new Thread(() -> {
            try {
                doResolve(ctx, id, choice);
            } catch (Exception e) {
                log("SYNC: could not resolve conflict: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            AppState.notifyState();
            requestSync();
        }, "teledrive-sync-resolve");
        t.setDaemon(true);
        t.start();
    }

    private static void doResolve(Context ctx, String id, String choice) throws IOException {
        synchronized (SYNC_LOCK) {
            Conflict c = null;
            synchronized (LOCK) {
                for (Conflict x : conflicts) if (x.id.equals(id)) { c = x; break; }
            }
            if (c == null) return;
            Config cfg = Config.load(ctx);
            Config.BackupFolder b = cfg.backupById(c.backupId);
            TelegramVfs tg = b == null ? null : telegramForBackup(ctx, cfg, b);
            if (b == null || tg == null) {
                log("SYNC: cannot resolve conflict — backup folder or Telegram account is missing");
                return;
            }
            String policy = normalizePolicy(b.policy);
            File localRoot = new File(b.localPath);
            String remoteRoot = remoteRootOf(b, localRoot);
            File lf = new File(localRoot, c.relPath);
            String remotePath = Vfs.join(remoteRoot, c.relPath);
            Map<String, Snap> sm;
            synchronized (LOCK) {
                Map<String, Snap> old = snaps.get(b.id);
                sm = old == null ? new LinkedHashMap<String, Snap>() : new LinkedHashMap<>(old);
            }
            boolean hasL = lf.isFile();
            Vfs.Entry rstat = null;
            try {
                Vfs.Entry re = tg.stat(remotePath);
                if (!re.dir) rstat = re;
            } catch (Vfs.NotFound ignored) { }
            boolean hasR = rstat != null;

            if ("local".equals(choice)) {
                if (!hasL) throw new IOException("The local file no longer exists — choose \"Keep Telegram\"");
                uploadFile(tg, remoteRoot, c.relPath, lf);
                Vfs.Entry after = tg.stat(remotePath);
                Snap ns = new Snap();
                ns.ls = lf.length();
                ns.lm = lf.lastModified();
                if ("telegram".equals(policy)) {
                    lf.delete();
                    ns.ls = 0;
                    ns.lm = 0;
                    ns.rs = after.size;
                    ns.rm = after.mtime;
                } else if ("local".equals(policy)) {
                    try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy: " + e.getMessage()); }
                } else {
                    ns.rs = after.size;
                    ns.rm = after.mtime;
                }
                sm.put(c.relPath, ns);
                log("SYNC: conflict " + c.relPath + " resolved — kept the phone version");
            } else if ("remote".equals(choice)) {
                if (!hasR) {
                    if (hasL && !lf.delete()) throw new IOException("Cannot delete local file");
                    sm.remove(c.relPath);
                    log("SYNC: conflict " + c.relPath + " resolved — kept Telegram (file was deleted there)");
                } else {
                    if ("local".equals(policy)) {
                        downloadFile(tg, remotePath, lf, rstat);
                        try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy: " + e.getMessage()); }
                        Snap ns = new Snap();
                        ns.ls = lf.length();
                        ns.lm = lf.lastModified();
                        sm.put(c.relPath, ns);
                    } else {
                        downloadFile(tg, remotePath, lf, rstat);
                        Snap ns = new Snap();
                        ns.ls = lf.length();
                        ns.lm = lf.lastModified();
                        ns.rs = rstat.size;
                        ns.rm = rstat.mtime;
                        sm.put(c.relPath, ns);
                    }
                    log("SYNC: conflict " + c.relPath + " resolved — kept the Telegram version");
                }
            } else {
                // keep both versions
                if (hasL && hasR) {
                    File copy = conflictCopyFile(localRoot, c.relPath);
                    if (!lf.renameTo(copy)) throw new IOException("Cannot rename local file to conflict copy");
                    downloadFile(tg, remotePath, lf, rstat);
                    Snap ns = new Snap();
                    ns.ls = lf.length();
                    ns.lm = lf.lastModified();
                    if ("local".equals(policy)) {
                        try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy: " + e.getMessage()); }
                    } else {
                        ns.rs = rstat.size;
                        ns.rm = rstat.mtime;
                    }
                    sm.put(c.relPath, ns);
                    log("SYNC: conflict " + c.relPath + " resolved — both versions kept (phone version saved as " + copy.getName() + ")");
                } else if (hasL) {
                    File copy = conflictCopyFile(localRoot, c.relPath);
                    if (!lf.renameTo(copy)) throw new IOException("Cannot rename local file to conflict copy");
                    sm.remove(c.relPath);
                    log("SYNC: conflict " + c.relPath + " resolved — both sides preserved (phone version renamed to " + copy.getName() + ")");
                } else if (hasR) {
                    if ("local".equals(policy)) {
                        downloadFile(tg, remotePath, lf, rstat);
                        try { tg.delete(remotePath); } catch (Exception e) { log("SYNC: could not remove Telegram copy: " + e.getMessage()); }
                        Snap ns = new Snap();
                        ns.ls = lf.length();
                        ns.lm = lf.lastModified();
                        sm.put(c.relPath, ns);
                    } else {
                        downloadFile(tg, remotePath, lf, rstat);
                        Snap ns = new Snap();
                        ns.ls = lf.length();
                        ns.lm = lf.lastModified();
                        ns.rs = rstat.size;
                        ns.rm = rstat.mtime;
                        sm.put(c.relPath, ns);
                    }
                    log("SYNC: conflict " + c.relPath + " resolved — Telegram version downloaded");
                }
            }
            synchronized (LOCK) {
                conflicts.removeIf(x -> x.id.equals(id));
                snaps.put(b.id, sm);
            }
            saveState();
        }
    }

    private static void notifyConflict(Config.BackupFolder b, Conflict c) {
        Context ctx = appCtx;
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(ctx);
            Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, NOTIF_CHANNEL) : new Notification.Builder(ctx);
            nb.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("TeleDrive sync conflict")
                    .setContentText(c.relPath + " changed on the phone and on Telegram")
                    .setStyle(new Notification.BigTextStyle().bigText(c.relPath + " in " + b.localPath
                            + " was changed on both the phone and Telegram. Open TeleDrive > Settings > Telegram backup & sync to keep local, keep Telegram or keep both."))
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(NOTIF_ID, nb.build());
        } catch (Exception e) {
            log("SYNC: conflict notification failed: " + e.getMessage());
        }
    }

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(NOTIF_CHANNEL, "TeleDrive sync", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Backup conflicts that need your decision");
            nm.createNotificationChannel(ch);
        } catch (Exception ignored) { }
    }

    // ---------- persistence ----------

    private static void loadStateLocked() {
        if (appCtx == null) return;
        File f = new File(appCtx.getFilesDir(), STATE_FILE);
        if (!f.exists()) return;
        try {
            JSONObject root = new JSONObject(new String(readAll(f), "UTF-8"));
            JSONObject bo = root.optJSONObject("backups");
            if (bo != null) {
                java.util.Iterator<String> it = bo.keys();
                while (it.hasNext()) {
                    String bid = it.next();
                    JSONObject fo = bo.optJSONObject(bid);
                    if (fo == null) continue;
                    Map<String, Snap> map = new LinkedHashMap<>();
                    java.util.Iterator<String> fit = fo.keys();
                    while (fit.hasNext()) {
                        String rel = fit.next();
                        JSONArray a = fo.optJSONArray(rel);
                        if (a == null || a.length() < 4) continue;
                        Snap s = new Snap();
                        s.ls = a.optLong(0);
                        s.lm = a.optLong(1);
                        s.rs = a.optLong(2);
                        s.rm = a.optLong(3);
                        map.put(rel, s);
                    }
                    snaps.put(bid, map);
                }
            }
            JSONArray ca = root.optJSONArray("conflicts");
            if (ca != null) {
                for (int i = 0; i < ca.length(); i++) {
                    JSONObject o = ca.optJSONObject(i);
                    if (o == null) continue;
                    Conflict c = new Conflict();
                    c.id = o.optString("id", UUID.randomUUID().toString());
                    c.backupId = o.optString("backupId", "");
                    c.relPath = o.optString("relPath", "");
                    c.backupLabel = o.optString("backupLabel", "");
                    c.detectedAt = o.optLong("detectedAt", 0);
                    c.localSize = o.optLong("localSize", 0);
                    c.remoteSize = o.optLong("remoteSize", 0);
                    c.localExists = o.optBoolean("localExists", false);
                    c.remoteExists = o.optBoolean("remoteExists", false);
                    conflicts.add(c);
                }
            }
            log("SYNC: state loaded (" + snaps.size() + " folder(s), " + conflicts.size() + " conflict(s))");
        } catch (Exception e) {
            log("SYNC: could not read saved state: " + e.getMessage());
        }
    }

    private static void saveState() {
        Context ctx = appCtx;
        if (ctx == null) return;
        try {
            JSONObject root = new JSONObject();
            JSONObject bo = new JSONObject();
            JSONArray ca = new JSONArray();
            synchronized (LOCK) {
                for (Map.Entry<String, Map<String, Snap>> e : snaps.entrySet()) {
                    JSONObject fo = new JSONObject();
                    for (Map.Entry<String, Snap> fe : e.getValue().entrySet()) {
                        JSONArray a = new JSONArray();
                        Snap s = fe.getValue();
                        a.put(s.ls);
                        a.put(s.lm);
                        a.put(s.rs);
                        a.put(s.rm);
                        fo.put(fe.getKey(), a);
                    }
                    bo.put(e.getKey(), fo);
                }
                for (Conflict c : conflicts) {
                    JSONObject o = new JSONObject();
                    o.put("id", c.id);
                    o.put("backupId", c.backupId);
                    o.put("relPath", c.relPath);
                    o.put("backupLabel", c.backupLabel);
                    o.put("detectedAt", c.detectedAt);
                    o.put("localSize", c.localSize);
                    o.put("remoteSize", c.remoteSize);
                    o.put("localExists", c.localExists);
                    o.put("remoteExists", c.remoteExists);
                    ca.put(o);
                }
            }
            root.put("backups", bo);
            root.put("conflicts", ca);
            File f = new File(ctx.getFilesDir(), STATE_FILE);
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(root.toString().getBytes("UTF-8"));
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(root.toString().getBytes("UTF-8"));
                }
                tmp.delete();
            }
        } catch (Exception e) {
            log("SYNC: could not save state: " + e.getMessage());
        }
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] buf = new byte[(int) Math.min(f.length(), 8 * 1024 * 1024)];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off == buf.length) return buf;
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        }
    }

    private static boolean isInteractive(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Exception e) {
            return true;
        }
    }

    private static void log(String msg) {
        AppState.addLog(msg);
        try { android.util.Log.i(LOG_TAG, msg); } catch (Exception ignored) { }
    }
}
