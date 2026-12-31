package com.teledrive.android;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.util.Base64;

import com.teledrive.android.core.LocalVfs;
import com.teledrive.android.core.TgApi;
import com.teledrive.android.core.TelegramVfs;
import com.teledrive.android.core.Vfs;
import com.teledrive.android.core.VfsRouter;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Keeps one live remote Vfs per configured profile and per linked Telegram account
 * (so DocumentsProvider, the local sharing servers and the in-app browser reuse the same
 * connection) and builds the shared router.
 */
public class MountRegistry {

    private static class Holder {
        String fp;
        Vfs vfs;
    }

    private static class TgHolder {
        String fp;
        TelegramVfs vfs;
    }

    private static final Map<String, Holder> CACHE = new HashMap<>();
    private static final Map<String, TgHolder> TG_CACHE = new HashMap<>();

    public static String sessionKey(String accountId) {
        return "tg_account_" + accountId;
    }

    /** One linked Telegram account with its live drive. */
    public static class TgMount {
        public Config.TgAccount account;
        public Vfs vfs;
    }

    /** All linked Telegram accounts (only those with a usable session), in config order. */
    public static synchronized List<TgMount> telegramMounts(Context ctx) {
        List<TgMount> out = new ArrayList<>();
        Config cfg = Config.load(ctx);
        for (Config.TgAccount a : cfg.tgAccounts) {
            Vfs v = telegram(ctx, a);
            if (v != null) {
                TgMount m = new TgMount();
                m.account = a;
                m.vfs = v;
                out.add(m);
            }
        }
        return out;
    }

    /** The Telegram drive of one specific account (null when not linked / invalid). */
    public static synchronized Vfs telegram(Context ctx, Config.TgAccount acc) {
        try {
            if (acc == null) return null;
            String apiId = acc.apiId == null ? "" : acc.apiId.trim();
            String apiHash = acc.apiHash == null ? "" : acc.apiHash.trim();
            if (apiId.isEmpty() || apiHash.isEmpty()) return null;
            String acctJson = new SecureStore(ctx).load(sessionKey(acc.id));
            if (acctJson == null) return null;
            JSONObject o = new JSONObject(acctJson);
            String key = o.optString("authKey", "");
            if (key.isEmpty()) return null;
            String fp = apiId + "|" + apiHash + "|" + key + "|" + o.optInt("dcId", 0) + "|"
                    + o.optString("host", "") + "|" + o.optInt("port", 0) + "|" + o.optLong("userId", 0);
            TgHolder h = TG_CACHE.get(acc.id);
            if (h != null && fp.equals(h.fp)) return h.vfs;
            if (h != null) {
                try { h.vfs.close(); } catch (Exception ignored) { }
                TG_CACHE.remove(acc.id);
            }
            int apiIdInt;
            try { apiIdInt = Integer.parseInt(apiId); } catch (Exception e) { return null; }
            int dcId = o.optInt("dcId", 4);
            String host = o.optString("host", "");
            int port = o.optInt("port", 443);
            long userId = o.optLong("userId", 0);
            byte[] authKey = Base64.decode(key, Base64.DEFAULT);
            TgApi api = new TgApi(apiIdInt, apiHash, userId, dcId, host, port, authKey,
                    msg -> tgLog(Config.folderNameOf(acc) + ": " + msg));
            TelegramVfs vfs = new TelegramVfs(api, msg -> tgLog(Config.folderNameOf(acc) + ": " + msg));
            TgHolder nh = new TgHolder();
            nh.fp = fp;
            nh.vfs = vfs;
            TG_CACHE.put(acc.id, nh);
            return vfs;
        } catch (Exception e) {
            AppState.addLog("Telegram mount unavailable: " + e.getMessage());
            return null;
        }
    }

    /** Backwards-compatible helper: the first linked Telegram account, if any. */
    public static synchronized Vfs telegram(Context ctx) {
        List<TgMount> all = telegramMounts(ctx);
        return all.isEmpty() ? null : all.get(0).vfs;
    }

    /** Drive of the account whose home-page folder has this name (case-insensitive); null if none. */
    public static synchronized Vfs telegramByFolder(Context ctx, String folderName) {
        Config cfg = Config.load(ctx);
        Config.TgAccount a = cfg.tgAccountByFolder(folderName);
        return a == null ? null : telegram(ctx, a);
    }

    private static void tgLog(String msg) {
        AppState.addLog("TG: " + msg);
        try { android.util.Log.i("TeleDriveTG", msg); } catch (Exception ignored) { }
    }

    public static synchronized void invalidateTelegram() {
        for (TgHolder h : TG_CACHE.values()) {
            try { h.vfs.close(); } catch (Exception ignored) { }
        }
        TG_CACHE.clear();
    }

    public static synchronized void invalidateTelegram(String accountId) {
        TgHolder h = TG_CACHE.remove(accountId);
        if (h != null) {
            try { h.vfs.close(); } catch (Exception ignored) { }
        }
    }

    public static synchronized void invalidateTelegramIndex() {
        for (TgHolder h : TG_CACHE.values()) h.vfs.invalidate();
    }

    public static synchronized void invalidateTelegramIndex(Config.TgAccount acc) {
        if (acc == null) return;
        TgHolder h = TG_CACHE.get(acc.id);
        if (h != null) h.vfs.invalidate();
    }

    public static synchronized Vfs get(Config.Profile p) {
        if (p == null) return null;
        String fp = p.fingerprint();
        Holder h = CACHE.get(p.id);
        if (h == null || !h.fp.equals(fp)) {
            h = new Holder();
            h.fp = fp;
            h.vfs = "smb".equalsIgnoreCase(p.protocol) ? new SmbRemote(p) : new FtpRemote(p);
            CACHE.put(p.id, h);
        }
        return h.vfs;
    }

    public static synchronized void invalidate(String id) {
        CACHE.remove(id);
    }

    public static synchronized void clear() {
        CACHE.clear();
    }

    /** Local folder exposed by the phone (full storage when allowed, app folder otherwise). */
    public static File localRoot(Context ctx) {
        File ext = Environment.getExternalStorageDirectory();
        boolean allowed;
        if (Build.VERSION.SDK_INT >= 30) {
            allowed = Environment.isExternalStorageManager();
        } else {
            allowed = ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        if (allowed && ext != null && ext.canRead()) return ext;
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = new File(ctx.getFilesDir(), "local");
        File share = new File(base, "Local");
        if (!share.exists()) share.mkdirs();
        return share;
    }

    public static String mountName(Config.Profile p, Set<String> used) {
        String n = p.name == null ? "" : p.name.trim();
        n = n.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (n.isEmpty()) n = "mount-" + p.id.substring(0, Math.min(4, p.id.length()));
        String base = n;
        int i = 2;
        while (!used.add(n.toLowerCase(Locale.US))) n = base + " (" + (i++) + ")";
        return n;
    }

    /** Router with everything configured for sharing to the network. */
    public static VfsRouter buildRouter(Context ctx, Config cfg) {
        File lr = cfg.shareLocal ? localRoot(ctx) : null;
        VfsRouter router = new VfsRouter(lr == null ? null : new LocalVfs(lr));
        if (cfg.shareTelegram) {
            Set<String> used = new HashSet<>();
            for (Config.TgAccount a : cfg.tgAccounts) {
                Vfs tg = telegram(ctx, a);
                if (tg == null) continue;
                String name = Config.folderNameOf(a);
                String base = name;
                int i = 2;
                while (!used.add(name.toLowerCase(Locale.US))) name = base + " (" + (i++) + ")";
                router.addTelegram(name, tg);
            }
        }
        if (cfg.shareMounts) {
            Set<String> used = new HashSet<>();
            for (Config.Profile p : cfg.profiles) {
                if (!p.mount) continue;
                String name = mountName(p, used);
                router.addMount(name, get(p));
            }
        }
        return router;
    }
}
