package com.teledrive.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Background upload queue for files copied into the Telegram drive.
 *
 * Incoming files are first staged in a local temporary folder
 * (Android/data/com.teledrive.android/files/stage) and then uploaded to Telegram in the
 * background. Progress (Telegram file id + next 512 KiB part + MD5) is persisted after every part
 * so uploads resume after network interruptions, app restarts and device reboots. All active and
 * pending transfers can be paused and resumed.
 */
public class UploadQueue {

    private static final String LOG_TAG = "TeleDriveUpload";
    private static final String QUEUE_FILE = "upload_queue.json";
    private static final String STAGE_DIR = "stage";
    /** Files above this size keep using the split uploader of {@link TelegramVfs#put}. */
    private static final long MAX_RESUMABLE = 1900L * 1024 * 1024;
    private static final int MAX_ATTEMPTS = 4;

    public static class Job {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        /** Home-page folder name of the Telegram account this upload belongs to. */
        public String accountFolder = "Telegram";
        /** Path inside the Telegram drive, e.g. /software/app.apk. */
        public String targetPath = "/";
        /** File in the local staging folder. */
        public String stagePath = "";
        public long size;
        public long done;
        /** pending | uploading | paused | failed */
        public String status = "pending";
        public String error = "";
        public int attempts;
        public long createdAt, updatedAt, retryAt;
        long fileId;
        int nextPart, totalParts;
        boolean big;
        String md5;
        public int msgId;
        boolean cancelRequested;

        public int percent() {
            if (size <= 0) return 0;
            return (int) Math.max(0, Math.min(100, (done * 100) / size));
        }
    }

    private static Context appCtx;
    private static boolean initialized;
    private static boolean paused;
    private static boolean workerRunning;
    private static boolean holdLogged;
    private static final List<Job> jobs = new ArrayList<>();
    private static final Object LOCK = new Object();

    // ---------- public API ----------

    public static void init(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            Context app = ctx.getApplicationContext();
            if (initialized && appCtx == app) return;
            appCtx = app;
            jobs.clear();
            paused = false;
            loadLocked();
            initialized = true;
            log("UPLOAD: queue ready (" + jobs.size() + " saved transfer(s), staging folder " + stageDir(app).getAbsolutePath() + ")");
        }
        ensureWorker();
    }

    public static File stageDir(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        File base = ext != null ? ext : ctx.getFilesDir();
        File d = new File(base, STAGE_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** Home-page folder name of a shared router path (/Folder/x/y -> Folder). */
    public static String folderOf(String fullPath) {
        String n = Vfs.norm(fullPath);
        if (!n.startsWith("/") || n.equals("/")) return "Telegram";
        int idx = n.indexOf('/', 1);
        String f = idx < 0 ? n.substring(1) : n.substring(1, idx);
        return f.isEmpty() ? "Telegram" : f;
    }

    /** Converts a shared router path (/Folder/x/y) to a Telegram-drive path (/x/y). */
    public static String toTelegramPath(String fullPath) {
        String n = Vfs.norm(fullPath);
        int idx = n.indexOf('/', 1);
        if (idx < 0) return "/";
        return Vfs.norm(n.substring(idx));
    }

    public static String toDisplayPath(String accountFolder, String telegramPath) {
        String f = accountFolder == null || accountFolder.trim().isEmpty() ? "Telegram" : accountFolder.trim();
        String n = Vfs.norm(telegramPath);
        return n.equals("/") ? "/" + f : "/" + f + n;
    }

    public static String toDisplayPath(Job j) {
        return toDisplayPath(j == null ? "Telegram" : j.accountFolder, j == null ? "/" : j.targetPath);
    }

    /** Keeps queued jobs pointing at the right account folder after the folder is renamed. */
    public static void renameAccountFolder(Context ctx, String oldFolder, String newFolder) {
        init(ctx);
        synchronized (LOCK) {
            boolean changed = false;
            for (Job j : jobs) {
                if (j.accountFolder != null && j.accountFolder.equalsIgnoreCase(oldFolder)) {
                    j.accountFolder = newFolder;
                    changed = true;
                }
            }
            if (changed) saveLocked();
        }
        AppState.notifyState();
    }

    /** Copies the content of a picked document into the staging folder and queues it. */
    public static Job stageFromUri(Context ctx, String fullTargetPath, Uri uri) throws IOException {
        init(ctx);
        String folder = folderOf(fullTargetPath);
        String tgPath = toTelegramPath(fullTargetPath);
        String name = Vfs.base(tgPath);
        if (name.isEmpty()) throw new IOException("Invalid file name");
        File stage = newStageFile(ctx, name);
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Cannot open the selected file");
        try (OutputStream os = new FileOutputStream(stage)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
        return addStaged(ctx, folder, tgPath, stage, true);
    }

    /** Copies a local file into the staging folder and queues it. */
    public static Job stageFromFile(Context ctx, String targetPath, File src, boolean deleteSource) throws IOException {
        init(ctx);
        String folder = folderOf(targetPath);
        String tgPath = toTelegramPath(targetPath);
        String name = Vfs.base(tgPath);
        File stage = newStageFile(ctx, name);
        try (InputStream in = new FileInputStream(src); OutputStream os = new FileOutputStream(stage)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (IOException e) {
            stage.delete();
            throw e;
        }
        if (deleteSource) {
            try { src.delete(); } catch (Exception ignored) { }
        }
        return addStaged(ctx, folder, tgPath, stage, true);
    }

    private static Job addStaged(Context ctx, String accountFolder, String tgPath, File stage, boolean logIt) throws IOException {
        if (stage.length() <= 0) {
            stage.delete();
            throw new IOException("Empty files cannot be stored on Telegram");
        }
        Job j = new Job();
        j.accountFolder = accountFolder == null || accountFolder.trim().isEmpty() ? "Telegram" : accountFolder.trim();
        j.name = Vfs.base(tgPath);
        j.targetPath = tgPath;
        j.stagePath = stage.getAbsolutePath();
        j.size = stage.length();
        j.createdAt = j.updatedAt = System.currentTimeMillis();
        synchronized (LOCK) {
            jobs.add(j);
            saveLocked();
            if (logIt) log("UPLOAD: staged " + j.name + " (" + j.size + " bytes) for " + toDisplayPath(j));
        }
        ensureWorker();
        AppState.notifyState();
        return j;
    }

    private static File newStageFile(Context ctx, String name) {
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (safe.length() > 80) {
            int dot = safe.lastIndexOf('.');
            String ext = dot > 0 && safe.length() - dot <= 12 ? safe.substring(dot) : "";
            safe = safe.substring(0, 80 - ext.length()) + ext;
        }
        return new File(stageDir(ctx), UUID.randomUUID().toString().substring(0, 8) + "-" + safe);
    }

    public static void kick() {
        ensureWorker();
    }

    public static void pauseAll() {
        synchronized (LOCK) {
            if (!initialized) return;
            if (paused) return;
            paused = true;
            saveLocked();
            log("UPLOAD: paused all transfers (" + jobs.size() + " in queue)");
        }
        AppState.notifyState();
    }

    public static void resumeAll() {
        synchronized (LOCK) {
            if (!initialized) return;
            paused = false;
            long now = System.currentTimeMillis();
            int n = 0;
            for (Job j : jobs) {
                if ("paused".equals(j.status)) {
                    j.status = "pending";
                    j.retryAt = 0;
                    n++;
                } else if ("pending".equals(j.status) && j.retryAt > now) {
                    j.retryAt = 0;
                }
            }
            saveLocked();
            log("UPLOAD: resumed transfers (" + n + " continuing, " + jobs.size() + " queued)");
        }
        ensureWorker();
        AppState.notifyState();
    }

    public static void retryFailed() {
        synchronized (LOCK) {
            if (!initialized) return;
            int n = 0;
            for (Job j : jobs) {
                if ("failed".equals(j.status)) {
                    j.status = "pending";
                    j.retryAt = 0;
                    j.attempts = 0;
                    j.error = "";
                    n++;
                }
            }
            if (n > 0) {
                paused = false;
                saveLocked();
                log("UPLOAD: retrying " + n + " failed transfer(s)");
            }
        }
        ensureWorker();
        AppState.notifyState();
    }

    public static void cancelJob(String id) {
        synchronized (LOCK) {
            Job j = findLocked(id);
            if (j == null) return;
            if ("uploading".equals(j.status)) {
                j.cancelRequested = true;
                log("UPLOAD: cancelling " + j.name + " ...");
            } else {
                jobs.remove(j);
                File s = new File(j.stagePath);
                if (s.exists()) s.delete();
                saveLocked();
                log("UPLOAD: removed " + j.name + " from the queue");
            }
        }
        AppState.notifyState();
    }

    public static void removeJob(String id) {
        synchronized (LOCK) {
            Job j = findLocked(id);
            if (j == null) return;
            if ("uploading".equals(j.status)) {
                j.cancelRequested = true;
                return;
            }
            jobs.remove(j);
            File s = new File(j.stagePath);
            if (s.exists()) s.delete();
            saveLocked();
        }
        AppState.notifyState();
    }

    public static boolean isPaused() {
        synchronized (LOCK) { return paused; }
    }

    public static List<Job> snapshot() {
        List<Job> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Job j : jobs) out.add(copy(j));
        }
        return out;
    }

    public static int count() {
        synchronized (LOCK) { return jobs.size(); }
    }

    /** Totals used by the Status tab and the notification. */
    public static String summary() {
        synchronized (LOCK) {
            int active = 0, pending = 0, pausedJ = 0, failed = 0;
            for (Job j : jobs) {
                if ("uploading".equals(j.status)) active++;
                else if ("pending".equals(j.status)) pending++;
                else if ("paused".equals(j.status)) pausedJ++;
                else if ("failed".equals(j.status)) failed++;
            }
            if (jobs.isEmpty()) return "Idle — no transfers";
            StringBuilder sb = new StringBuilder();
            if (paused) sb.append("Paused");
            else if (ActivityGate.isUserActive()) sb.append("Paused (device in use)");
            else if (active > 0) sb.append("Uploading");
            else sb.append("Running");
            sb.append(" · ").append(active).append(" active · ").append(pending).append(" pending");
            if (pausedJ > 0) sb.append(" · ").append(pausedJ).append(" paused");
            if (failed > 0) sb.append(" · ").append(failed).append(" failed");
            return sb.toString();
        }
    }

    /** Upload summary for the service notification (null when nothing is queued). */
    public static String notificationLine() {
        synchronized (LOCK) {
            if (jobs.isEmpty()) return null;
            int active = 0, pending = 0, failed = 0;
            Job cur = null;
            for (Job j : jobs) {
                if ("uploading".equals(j.status)) { active++; cur = j; }
                else if ("pending".equals(j.status) || "paused".equals(j.status)) pending++;
                else if ("failed".equals(j.status)) failed++;
            }
            if (paused) return "Uploads paused (" + jobs.size() + " queued)";
            if (ActivityGate.isUserActive()) return "Uploads paused — device in use (" + jobs.size() + " queued)";
            if (cur != null) return "Uploading " + cur.name + " " + cur.percent() + "% (" + (active + pending) + " queued)";
            if (pending > 0) return pending + " upload(s) waiting";
            if (failed > 0) return failed + " upload(s) failed";
            return null;
        }
    }

    /** True when the saved queue file contains transfers that should run after a reboot. */
    public static boolean hasPendingOnDisk(Context ctx) {
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), QUEUE_FILE);
            if (!f.exists()) return false;
            String s = new String(readFileBytes(f), "UTF-8");
            return s.contains("\"pending\"") || s.contains("\"uploading\"") || s.contains("\"paused\"");
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- worker ----------

    private static void ensureWorker() {
        synchronized (LOCK) {
            if (!initialized || workerRunning || appCtx == null) return;
            workerRunning = true;
            Thread t = new Thread(UploadQueue::loop, "teledrive-upload");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void loop() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
        UploadThrottle.setBackground(true);
        while (true) {
            Job next = null;
            long sleepMs = 500;
            boolean notify = false;
            synchronized (LOCK) {
                if (!initialized || paused) {
                    workerRunning = false;
                    return;
                }
                long now = System.currentTimeMillis();
                long earliest = Long.MAX_VALUE;
                boolean anyPending = false;
                boolean hold = ActivityGate.isUserActive();
                for (Job j : jobs) {
                    if (!"pending".equals(j.status)) continue;
                    anyPending = true;
                    if (hold) continue;
                    if (j.retryAt <= now) { next = j; break; }
                    earliest = Math.min(earliest, j.retryAt);
                }
                if (!anyPending) {
                    holdLogged = false;
                    workerRunning = false;
                    return;
                }
                if (hold) {
                    // Keep the queue alive but yield all Telegram bandwidth while the device is in use.
                    sleepMs = 750;
                    if (!holdLogged) {
                        holdLogged = true;
                        log("UPLOAD: paused — device is in use (playing/downloading/browsing)");
                        notify = true;
                    }
                } else {
                    if (holdLogged) {
                        holdLogged = false;
                        log("UPLOAD: device idle — continuing background uploads");
                        notify = true;
                    }
                    if (next != null) {
                        next.status = "uploading";
                        next.updatedAt = now;
                        next.cancelRequested = false;
                    } else {
                        sleepMs = Math.max(250, Math.min(5000, earliest - now));
                    }
                }
            }
            if (notify) AppState.notifyState();
            if (next == null) {
                try { Thread.sleep(sleepMs); } catch (InterruptedException ik) { synchronized (LOCK) { workerRunning = false; } return; }
                continue;
            }
            try {
                process(next);
            } catch (Throwable t) {
                scheduleRetry(next, "Unexpected error: " + t, false);
            }
            AppState.notifyState();
        }
    }

    private static void process(final Job j) {
        Context ctx = appCtx;
        try {
            if (ActivityGate.isUserActive()) {
                synchronized (LOCK) {
                    j.status = "pending";
                    j.retryAt = 0;
                    j.updatedAt = System.currentTimeMillis();
                    saveLocked();
                }
                return;
            }
            if (!isNetworkAvailable(ctx)) {
                waitForNetwork(j);
                return;
            }
            File stage = new File(j.stagePath);
            if (!stage.isFile()) {
                scheduleRetry(j, "Staged file is missing: " + j.stagePath, true);
                return;
            }
            if (stage.length() != j.size) {
                scheduleRetry(j, "Staged file changed size (expected " + j.size + ", found " + stage.length() + ")", true);
                return;
            }
            Vfs vfs = MountRegistry.telegramByFolder(ctx, j.accountFolder);
            if (!(vfs instanceof TelegramVfs)) {
                scheduleRetry(j, "Telegram account \"" + j.accountFolder + "\" is not linked", false);
                return;
            }
            final TelegramVfs tg = (TelegramVfs) vfs;
            tg.ensureDir(Vfs.parent(j.targetPath));
            if (j.msgId > 0) {
                // Telegram accepted the bytes earlier; only the drive index update is pending.
                tg.commitUploadedNode(j.targetPath, j.size, j.msgId);
                finish(j, "UPLOAD: completed " + j.name + " (" + j.size + " bytes) -> " + toDisplayPath(j) + " (index updated after resume)");
                return;
            }
            if (j.size > MAX_RESUMABLE) {
                tg.put(j.targetPath, stage);
                finish(j, "UPLOAD: completed " + j.name + " (" + j.size + " bytes, split upload) -> " + toDisplayPath(j));
                return;
            }
            final TgApi.UploadHandle h = new TgApi.UploadHandle();
            h.fileId = j.fileId;
            h.nextPart = j.nextPart;
            h.totalParts = j.totalParts;
            h.big = j.big;
            h.md5 = j.md5;
            if (h.nextPart > 0) {
                j.done = Math.min(j.size, (long) h.nextPart * TgApi.CHUNK);
                log("UPLOAD: resuming " + j.name + " at part " + (h.nextPart + 1) + "/" + h.totalParts + " (" + j.percent() + "%)");
            } else {
                log("UPLOAD: started " + j.name + " (" + j.size + " bytes) -> " + toDisplayPath(j));
            }
            int msgId = tg.uploadPartsResumable(j.targetPath, stage, h, new TgApi.UploadProgress() {
                @Override public void onProgress(long done, long total) {
                    synchronized (LOCK) {
                        j.fileId = h.fileId;
                        j.nextPart = h.nextPart;
                        j.totalParts = h.totalParts;
                        j.big = h.big;
                        j.md5 = h.md5;
                        j.done = done;
                        j.updatedAt = System.currentTimeMillis();
                        saveLocked();
                    }
                }

                @Override public boolean cancelled() {
                    synchronized (LOCK) { return j.cancelRequested || paused || ActivityGate.isUserActive(); }
                }
            });
            synchronized (LOCK) {
                j.fileId = h.fileId;
                j.nextPart = h.nextPart;
                j.totalParts = h.totalParts;
                j.big = h.big;
                j.md5 = h.md5;
                j.msgId = msgId;
                j.done = j.size;
                j.updatedAt = System.currentTimeMillis();
                saveLocked();
            }
            boolean cancelled;
            synchronized (LOCK) {
                cancelled = j.cancelRequested;
                if (cancelled) {
                    jobs.remove(j);
                    File s = new File(j.stagePath);
                    if (s.exists()) s.delete();
                    saveLocked();
                }
            }
            if (cancelled) {
                log("UPLOAD: cancelled " + j.name + " (staged file removed)");
                return;
            }
            if (ActivityGate.isUserActive()) {
                synchronized (LOCK) {
                    j.status = "pending";
                    j.retryAt = 0;
                    j.updatedAt = System.currentTimeMillis();
                    saveLocked();
                }
                log("UPLOAD: holding index update for " + j.name + " until device is idle");
                return;
            }
            tg.commitUploadedNode(j.targetPath, j.size, msgId);
            finish(j, "UPLOAD: completed " + j.name + " (" + j.size + " bytes) -> " + toDisplayPath(j));
        } catch (TgApi.UploadCancelled ce) {
            synchronized (LOCK) {
                if (j.cancelRequested) {
                    jobs.remove(j);
                    File s = new File(j.stagePath);
                    if (s.exists()) s.delete();
                    saveLocked();
                    log("UPLOAD: cancelled " + j.name + " (staged file removed)");
                } else if (paused) {
                    j.status = "paused";
                    j.done = Math.min(j.size, (long) j.nextPart * TgApi.CHUNK);
                    j.updatedAt = System.currentTimeMillis();
                    saveLocked();
                    log("UPLOAD: paused " + j.name + " at part " + j.nextPart + "/" + Math.max(1, j.totalParts) + " (" + j.percent() + "%)");
                } else {
                    // Automatically yielded because a user started playing/downloading/browsing.
                    j.status = "pending";
                    j.retryAt = 0;
                    j.done = Math.min(j.size, (long) j.nextPart * TgApi.CHUNK);
                    j.updatedAt = System.currentTimeMillis();
                    saveLocked();
                    log("UPLOAD: yielded " + j.name + " at part " + j.nextPart + "/" + Math.max(1, j.totalParts)
                            + " (" + j.percent() + "%) — device in use, will resume when idle");
                }
            }
        } catch (TgApi.SessionExpired se) {
            scheduleRetry(j, "Telegram session expired — link the account again in Settings", true);
        } catch (Vfs.NotFound | Vfs.Denied pe) {
            scheduleRetry(j, pe.getMessage(), true);
        } catch (Exception e) {
            scheduleRetry(j, e.getMessage() == null ? e.toString() : e.getMessage(), false);
        }
    }

    private static void waitForNetwork(Job j) {
        synchronized (LOCK) {
            j.error = "Waiting for network";
            j.status = "pending";
            j.retryAt = System.currentTimeMillis() + 5000;
            j.updatedAt = System.currentTimeMillis();
            saveLocked();
        }
    }

    private static void finish(Job j, String message) {
        synchronized (LOCK) {
            jobs.remove(j);
            File s = new File(j.stagePath);
            if (s.exists()) s.delete();
            saveLocked();
        }
        log(message);
    }

    private static void scheduleRetry(Job j, String error, boolean permanent) {
        synchronized (LOCK) {
            if (j.cancelRequested) {
                jobs.remove(j);
                File s = new File(j.stagePath);
                if (s.exists()) s.delete();
                saveLocked();
                log("UPLOAD: cancelled " + j.name);
                return;
            }
            j.error = error == null ? "Unknown error" : error;
            j.updatedAt = System.currentTimeMillis();
            if (!permanent) j.attempts++;
            if (permanent || j.attempts >= MAX_ATTEMPTS) {
                j.status = "failed";
                j.retryAt = 0;
                log("UPLOAD: FAILED " + j.name + " -> " + toDisplayPath(j) + ": " + j.error
                        + (j.attempts > 0 ? " (after " + j.attempts + " attempt(s))" : ""));
            } else {
                j.status = "pending";
                long delay = Math.min(60000L, 3000L * j.attempts * j.attempts);
                j.retryAt = System.currentTimeMillis() + delay;
                log("UPLOAD: retry " + j.name + " in " + (delay / 1000) + "s (attempt " + j.attempts + "/" + MAX_ATTEMPTS + "): " + j.error);
            }
            saveLocked();
        }
    }

    // ---------- persistence ----------

    private static void loadLocked() {
        File f = new File(appCtx.getFilesDir(), QUEUE_FILE);
        if (!f.exists()) return;
        try {
            JSONObject o = new JSONObject(new String(readFileBytes(f), "UTF-8"));
            paused = o.optBoolean("paused", false);
            JSONArray arr = o.optJSONArray("jobs");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject jo = arr.optJSONObject(i);
                    if (jo == null) continue;
                    Job j = new Job();
                    j.id = jo.optString("id", UUID.randomUUID().toString());
                    j.name = jo.optString("name", "");
                    j.accountFolder = jo.optString("accountFolder", "Telegram");
                    j.targetPath = Vfs.norm(jo.optString("targetPath", "/"));
                    j.stagePath = jo.optString("stagePath", "");
                    j.size = jo.optLong("size", 0);
                    j.done = jo.optLong("done", 0);
                    j.status = jo.optString("status", "pending");
                    if ("uploading".equals(j.status)) j.status = "pending";
                    j.error = jo.optString("error", "");
                    j.attempts = jo.optInt("attempts", 0);
                    j.createdAt = jo.optLong("createdAt", 0);
                    j.updatedAt = jo.optLong("updatedAt", 0);
                    j.retryAt = jo.optLong("retryAt", 0);
                    j.fileId = jo.optLong("fileId", 0);
                    j.nextPart = jo.optInt("nextPart", 0);
                    j.totalParts = jo.optInt("totalParts", 0);
                    j.big = jo.optBoolean("big", false);
                    j.md5 = jo.isNull("md5") ? null : jo.optString("md5", null);
                    j.msgId = jo.optInt("msgId", 0);
                    jobs.add(j);
                }
            }
            if (!jobs.isEmpty()) {
                log("UPLOAD: restored " + jobs.size() + " transfer(s) from the saved queue" + (paused ? " (paused)" : ""));
            }
        } catch (Exception e) {
            log("UPLOAD: could not read the saved queue: " + e.getMessage());
        }
    }

    private static void saveLocked() {
        if (appCtx == null) return;
        try {
            JSONObject root = new JSONObject();
            root.put("paused", paused);
            JSONArray arr = new JSONArray();
            for (Job j : jobs) {
                JSONObject o = new JSONObject();
                o.put("id", j.id);
                o.put("name", j.name);
                o.put("accountFolder", j.accountFolder);
                o.put("targetPath", j.targetPath);
                o.put("stagePath", j.stagePath);
                o.put("size", j.size);
                o.put("done", j.done);
                o.put("status", j.status);
                o.put("error", j.error);
                o.put("attempts", j.attempts);
                o.put("createdAt", j.createdAt);
                o.put("updatedAt", j.updatedAt);
                o.put("retryAt", j.retryAt);
                o.put("fileId", j.fileId);
                o.put("nextPart", j.nextPart);
                o.put("totalParts", j.totalParts);
                o.put("big", j.big);
                o.put("md5", j.md5);
                o.put("msgId", j.msgId);
                arr.put(o);
            }
            root.put("jobs", arr);
            File f = new File(appCtx.getFilesDir(), QUEUE_FILE);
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
            log("UPLOAD: could not save queue: " + e.getMessage());
        }
    }

    private static Job findLocked(String id) {
        for (Job j : jobs) if (j.id.equals(id)) return j;
        return null;
    }

    private static Job copy(Job o) {
        Job j = new Job();
        j.id = o.id;
        j.name = o.name;
        j.accountFolder = o.accountFolder;
        j.targetPath = o.targetPath;
        j.stagePath = o.stagePath;
        j.size = o.size;
        j.done = o.done;
        j.status = o.status;
        j.error = o.error;
        j.attempts = o.attempts;
        j.createdAt = o.createdAt;
        j.updatedAt = o.updatedAt;
        j.retryAt = o.retryAt;
        j.fileId = o.fileId;
        j.nextPart = o.nextPart;
        j.totalParts = o.totalParts;
        j.big = o.big;
        j.md5 = o.md5;
        j.msgId = o.msgId;
        return j;
    }

    private static byte[] readFileBytes(File f) throws IOException {
        byte[] buf = new byte[(int) Math.min(f.length(), 4 * 1024 * 1024)];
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

    public static boolean isNetworkAvailable(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    private static void log(String msg) {
        AppState.addLog(msg);
        try { android.util.Log.i(LOG_TAG, msg); } catch (Exception ignored) { }
    }
}
