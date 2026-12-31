package com.teledrive.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the sharing service after boot when FTP/SMB sharing is configured. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String action = intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
            Config cfg = Config.load(context);
            boolean queued = UploadQueue.hasPendingOnDisk(context);
            if (cfg.ftpEnabled || cfg.smbEnabled || cfg.s3Enabled || cfg.backgroundEnabled || !cfg.backups.isEmpty() || queued) {
                AppState.config = cfg;
                AppState.addLog("BG: restarting background service after boot (background=" + cfg.backgroundEnabled
                        + ", backups=" + cfg.backups.size() + ", queued uploads=" + queued + ")");
                TeleDriveService.start(context);
            }
        } catch (Exception ignored) { }
    }
}
