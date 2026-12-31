package com.teledrive.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import com.teledrive.android.core.Discovery;
import com.teledrive.android.core.FtpServerCore;
import com.teledrive.android.core.S3ServerCore;
import com.teledrive.android.core.SimpleUserStore;
import com.teledrive.android.core.SmbServerCore;
import com.teledrive.android.core.Vfs;
import com.teledrive.android.core.VfsRouter;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** Foreground service that hosts the FTP + SMB servers, discovery beacon and mDNS advertisement. */
public class TeleDriveService extends Service {

    public static final String ACTION_START = "com.teledrive.android.action.START";
    public static final String ACTION_RESTART = "com.teledrive.android.action.RESTART";
    public static final String ACTION_STOP = "com.teledrive.android.action.STOP";
    private static final String CHANNEL = "teledrive";
    private static final int NOTIF_ID = 1001;

    private static final long HEARTBEAT_MS = 20_000L;

    private Discovery discovery;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener regFtp, regSmb;
    private HandlerThread bgThread;
    private Handler bgHandler;
    private ConnectivityManager.NetworkCallback netCallback;
    private boolean netCallbackRegistered;
    private int heartbeatCount;
    private String lastNotifText = "";

    public static void start(Context c) {
        Intent i = new Intent(c, TeleDriveService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    public static void restart(Context c) {
        Intent i = new Intent(c, TeleDriveService.class).setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    public static void stop(Context c) {
        c.stopService(new Intent(c, TeleDriveService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "TeleDrive sharing", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopBackgroundWork();
            stopEverything();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundCompat();
        AppState.init(this);
        startEverything();
        startBackgroundWork();
        return START_STICKY;
    }

    /** Starts the upload queue worker, the sync engine, the network monitor and the watchdog. */
    private void startBackgroundWork() {
        Config cfg = AppState.cfg(this);
        UploadQueue.init(this);
        UploadQueue.kick();
        if (SyncEngine.isRunning() || !cfg.backups.isEmpty()) SyncEngine.start(this);
        if (bgThread == null) {
            bgThread = new HandlerThread("teledrive-bg");
            bgThread.start();
            bgHandler = new Handler(bgThread.getLooper());
        }
        registerNetworkCallback();
        bgHandler.removeCallbacks(heartbeat);
        bgHandler.postDelayed(heartbeat, HEARTBEAT_MS);
        if (cfg.backgroundEnabled) {
            AppState.addLog("BG: background operation enabled — service keeps sharing, backup and uploads alive");
        }
    }

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            try {
                heartbeatCount++;
                // Refresh the notification with live upload / sync information.
                String line = buildStatusText();
                if (!line.equals(lastNotifText)) {
                    lastNotifText = line;
                    updateNotification();
                }
                // Watchdog: if a sharing server stopped answering, restart it.
                if (heartbeatCount % 3 == 0) {
                    Config cfg = AppState.cfg(TeleDriveService.this);
                    boolean ftpDead = cfg.ftpEnabled && AppState.ftpRunning && !portOpen(AppState.ftpPort);
                    boolean smbDead = cfg.smbEnabled && AppState.smbRunning && !portOpen(AppState.smbPort);
                    boolean s3Dead = cfg.s3Enabled && AppState.s3Running && !portOpen(AppState.s3Port);
                    if (ftpDead || smbDead || s3Dead) {
                        AppState.addLog("BG: watchdog detected a stopped sharing server (FTP " + (ftpDead ? "dead" : "ok")
                                + ", SMB " + (smbDead ? "dead" : "ok") + ", S3 " + (s3Dead ? "dead" : "ok") + "), restarting");
                        startEverything();
                    }
                }
                if (AppState.config != null && !AppState.config.backups.isEmpty() && !SyncEngine.isRunning()) {
                    SyncEngine.start(TeleDriveService.this);
                }
            } catch (Throwable t) {
                AppState.addLog("BG: heartbeat error: " + t);
            }
            if (bgHandler != null) bgHandler.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 700);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void registerNetworkCallback() {
        if (netCallbackRegistered) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    AppState.addLog("BG: network available");
                    if (bgHandler != null) bgHandler.post(() -> {
                        UploadQueue.kick();
                        SyncEngine.onNetworkAvailable();
                    });
                }

                @Override public void onLost(Network network) {
                    AppState.addLog("BG: network lost — transfers will pause and retry when it returns");
                }
            };
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.registerNetworkCallback(req, netCallback, bgHandler);
            netCallbackRegistered = true;
        } catch (Exception e) {
            AppState.addLog("BG: network monitor unavailable: " + e.getMessage());
        }
    }

    private void unregisterNetworkCallback() {
        if (!netCallbackRegistered) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null && netCallback != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) { }
        netCallback = null;
        netCallbackRegistered = false;
    }

    private void stopBackgroundWork() {
        unregisterNetworkCallback();
        if (bgHandler != null) {
            bgHandler.removeCallbacks(heartbeat);
            bgHandler = null;
        }
        if (bgThread != null) {
            try { bgThread.quitSafely(); } catch (Exception ignored) { }
            bgThread = null;
        }
        try { SyncEngine.stop(); } catch (Exception ignored) { }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Keep the foreground service (and sharing / sync / uploads) alive when the app is swiped away.
        AppState.addLog("BG: app removed from recents — service stays alive");
        super.onTaskRemoved(rootIntent);
    }

    private void startForegroundCompat() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            try { startForeground(NOTIF_ID, n); } catch (Exception ignored) { }
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        String text = buildStatusText();
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("TeleDrive sharing")
                .setContentText(text.trim())
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    private String buildStatusText() {
        String text = (AppState.ftpRunning ? "FTP :" + AppState.ftpPort + "  " : "")
                + (AppState.smbRunning ? "SMB :" + AppState.smbPort + (AppState.s3Running ? "  " : "") : "")
                + (AppState.s3Running ? "S3 :" + AppState.s3Port : "");
        String up = UploadQueue.notificationLine();
        if (up != null) text = (text.trim().isEmpty() ? "" : text.trim() + "  ·  ") + up;
        if (text.trim().isEmpty()) text = "Background sync & uploads running";
        return text.trim();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            try { nm.notify(NOTIF_ID, buildNotification()); } catch (Exception ignored) { }
        }
    }

    private synchronized void startEverything() {
        stopServers();
        Config cfg = AppState.cfg(this);
        MountRegistry.clear();
        VfsRouter router = MountRegistry.buildRouter(this, cfg);
        AppState.router = router;
        AppState.serviceError = "";
        AppState.ftpError = "";
        AppState.smbError = "";
        AppState.s3Error = "";

        if (cfg.ftpEnabled) {
            File tmp = new File(getCacheDir(), "ftp-tmp");
            if (!tmp.exists()) tmp.mkdirs();
            FtpServerCore ftp = new FtpServerCore(cfg.ftpPort, "0.0.0.0", router,
                    new SimpleUserStore(new ArrayList<>(cfg.users)), tmp, AppState::addLog);
            try {
                int p = ftp.start();
                AppState.ftpServer = ftp;
                AppState.ftpRunning = true;
                AppState.ftpPort = p;
                AppState.addLog("FTP server listening on 0.0.0.0:" + p + " (" + cfg.users.size() + " user(s))");
            } catch (Exception e) {
                // Ports below 1024 cannot be bound by unprivileged Android apps; retry on a high port.
                int alt = cfg.ftpPort < 1024 ? cfg.ftpPort + 2000 : -1;
                boolean ok = false;
                if (alt > 0) {
                    FtpServerCore ftp2 = new FtpServerCore(alt, "0.0.0.0", router,
                            new SimpleUserStore(new ArrayList<>(cfg.users)), tmp, AppState::addLog);
                    try {
                        int p = ftp2.start();
                        AppState.ftpServer = ftp2;
                        AppState.ftpRunning = true;
                        AppState.ftpPort = p;
                        AppState.addLog("FTP port " + cfg.ftpPort + " unavailable (" + e.getMessage() + "), using " + p);
                        AppState.addLog("FTP server listening on 0.0.0.0:" + p + " (" + cfg.users.size() + " user(s))");
                        ok = true;
                    } catch (Exception e2) {
                        AppState.addLog("FTP fallback port " + alt + " failed: " + e2.getMessage());
                    }
                }
                if (!ok) {
                    AppState.ftpRunning = false;
                    AppState.ftpPort = cfg.ftpPort;
                    AppState.ftpError = String.valueOf(e.getMessage());
                    AppState.addLog("FTP server failed: " + e.getMessage());
                }
            }
        } else {
            AppState.ftpRunning = false;
            AppState.ftpPort = cfg.ftpPort;
        }

        if (cfg.smbEnabled) {
            File tmp = new File(getCacheDir(), "smb-tmp");
            if (!tmp.exists()) tmp.mkdirs();
            SmbServerCore smb = new SmbServerCore(cfg.smbPort, "0.0.0.0", router,
                    new SimpleUserStore(new ArrayList<>(cfg.users)), tmp, AppState::addLog);
            try {
                int p = smb.start();
                AppState.smbServer = smb;
                AppState.smbRunning = true;
                AppState.smbPort = p;
                AppState.addLog("SMB server listening on 0.0.0.0:" + p + " (" + cfg.users.size() + " user(s))");
            } catch (Exception e) {
                // Ports below 1024 cannot be bound by unprivileged Android apps; retry on a high port.
                int alt = cfg.smbPort < 1024 ? cfg.smbPort + 4000 : -1;
                boolean ok = false;
                if (alt > 0) {
                    SmbServerCore smb2 = new SmbServerCore(alt, "0.0.0.0", router,
                            new SimpleUserStore(new ArrayList<>(cfg.users)), tmp, AppState::addLog);
                    try {
                        int p = smb2.start();
                        AppState.smbServer = smb2;
                        AppState.smbRunning = true;
                        AppState.smbPort = p;
                        AppState.addLog("SMB port " + cfg.smbPort + " unavailable (" + e.getMessage() + "), using " + p);
                        AppState.addLog("SMB server listening on 0.0.0.0:" + p + " (" + cfg.users.size() + " user(s))");
                        ok = true;
                    } catch (Exception e2) {
                        AppState.addLog("SMB fallback port " + alt + " failed: " + e2.getMessage());
                    }
                }
                if (!ok) {
                    AppState.smbRunning = false;
                    AppState.smbPort = cfg.smbPort;
                    AppState.smbError = String.valueOf(e.getMessage());
                    AppState.addLog("SMB server failed: " + e.getMessage());
                }
            }
        } else {
            AppState.smbRunning = false;
            AppState.smbPort = cfg.smbPort;
        }

        // S3-compatible gateway: other apps store files on Telegram through it
        if (cfg.s3Enabled) {
            Vfs tg = router.telegram();
            if (tg == null) {
                AppState.s3Running = false;
                AppState.s3Port = cfg.s3Port;
                AppState.s3Error = "No Telegram account is linked";
                AppState.addLog("S3 server not started: no Telegram account is linked");
            } else {
                File tmp = new File(getCacheDir(), "s3-tmp");
                if (!tmp.exists()) tmp.mkdirs();
                S3ServerCore s3 = new S3ServerCore(cfg.s3Port, "0.0.0.0", tg, cfg.s3AccessKey, cfg.s3SecretKey, tmp, AppState::addLog);
                try {
                    int p = s3.start();
                    AppState.s3Server = s3;
                    AppState.s3Running = true;
                    AppState.s3Port = p;
                    AppState.addLog("S3 server listening on 0.0.0.0:" + p + " (buckets = folders in the Telegram drive)");
                } catch (Exception e) {
                    AppState.s3Running = false;
                    AppState.s3Port = cfg.s3Port;
                    AppState.s3Error = String.valueOf(e.getMessage());
                    AppState.addLog("S3 server failed: " + e.getMessage());
                }
            }
        } else {
            AppState.s3Running = false;
            AppState.s3Port = cfg.s3Port;
        }

        // UDP discovery beacon
        try {
            discovery = new Discovery(cfg.deviceName,
                    AppState.ftpRunning ? AppState.ftpPort : 0,
                    AppState.smbRunning ? AppState.smbPort : 0,
                    new Discovery.Listener() {
                        @Override public void onPeers(List<Discovery.Peer> peers) {
                            List<AppState.Peer> out = new ArrayList<>();
                            for (Discovery.Peer p : peers) {
                                AppState.Peer q = new AppState.Peer();
                                q.name = p.name;
                                q.host = p.host;
                                q.ftpPort = p.ftpPort;
                                q.smbPort = p.smbPort;
                                q.seen = p.seen;
                                out.add(q);
                            }
                            AppState.setPeers(out);
                        }
                        @Override public void onLog(String message) {
                            AppState.addLog(message);
                        }
                    });
            discovery.start();
            AppState.discoveryRunning = true;
        } catch (Exception e) {
            AppState.discoveryRunning = false;
            AppState.addLog("Discovery failed: " + e.getMessage());
        }

        registerNsd(cfg);
        AppState.serviceRunning = true;
        AppState.addLog("Sharing started");
        AppState.notifyState();
        updateNotification();
    }

    private void registerNsd(Config cfg) {
        unregisterNsd();
        try {
            nsdManager = (NsdManager) getSystemService(NSD_SERVICE);
            if (nsdManager == null) return;
            String base = (cfg.deviceName == null || cfg.deviceName.isEmpty() ? "Android" : cfg.deviceName) + " TeleDrive";
            if (AppState.ftpRunning) {
                NsdServiceInfo s = new NsdServiceInfo();
                s.setServiceName(base + " FTP");
                s.setServiceType("_ftp._tcp");
                s.setPort(AppState.ftpPort);
                regFtp = emptyRegListener();
                try { nsdManager.registerService(s, NsdManager.PROTOCOL_DNS_SD, regFtp); } catch (Exception ignored) { }
            }
            if (AppState.smbRunning) {
                NsdServiceInfo s = new NsdServiceInfo();
                s.setServiceName(base + " SMB");
                s.setServiceType("_smb._tcp");
                s.setPort(AppState.smbPort);
                regSmb = emptyRegListener();
                try { nsdManager.registerService(s, NsdManager.PROTOCOL_DNS_SD, regSmb); } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        }
    }

    private NsdManager.RegistrationListener emptyRegListener() {
        return new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) { }
            @Override public void onRegistrationFailed(NsdServiceInfo info, int errorCode) { }
            @Override public void onServiceUnregistered(NsdServiceInfo info) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) { }
        };
    }

    private void unregisterNsd() {
        try { if (nsdManager != null && regFtp != null) nsdManager.unregisterService(regFtp); } catch (Exception ignored) { }
        try { if (nsdManager != null && regSmb != null) nsdManager.unregisterService(regSmb); } catch (Exception ignored) { }
        regFtp = null;
        regSmb = null;
    }

    private synchronized void stopServers() {
        if (AppState.ftpServer != null) {
            try { AppState.ftpServer.stop(); } catch (Exception ignored) { }
            AppState.ftpServer = null;
        }
        if (AppState.smbServer != null) {
            try { AppState.smbServer.stop(); } catch (Exception ignored) { }
            AppState.smbServer = null;
        }
        if (AppState.s3Server != null) {
            try { AppState.s3Server.stop(); } catch (Exception ignored) { }
            AppState.s3Server = null;
        }
        AppState.ftpRunning = false;
        AppState.smbRunning = false;
        AppState.s3Running = false;
        if (discovery != null) {
            try { discovery.stop(); } catch (Exception ignored) { }
            discovery = null;
        }
        AppState.discoveryRunning = false;
        AppState.peers.clear();
        unregisterNsd();
    }

    private synchronized void stopEverything() {
        stopServers();
        AppState.serviceRunning = false;
        AppState.router = null;
        AppState.addLog("Sharing stopped");
        AppState.notifyState();
    }

    @Override
    public void onDestroy() {
        stopBackgroundWork();
        stopEverything();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
