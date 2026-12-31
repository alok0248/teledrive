package com.teledrive.android;

import android.content.Context;
import android.os.Build;

import com.teledrive.android.core.ShareUser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * All app configuration (remote mount profiles, sharing accounts, FTP/SMB server settings,
 * API keys). Serialized to JSON and stored encrypted through SecureStore.
 */
public class Config {

    public static class Profile {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        public String protocol = "ftp"; // "ftp" or "smb"
        public String host = "";
        public int port = 2121;
        public String user = "";
        public String pass = "";
        public String domain = "";      // SMB workgroup/domain (may be empty)
        public String root = "/";       // FTP: remote folder, SMB: "share[/sub/path]"
        public boolean mount = true;    // expose in Android's storage framework and /Mounts

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("protocol", protocol);
            o.put("host", host);
            o.put("port", port);
            o.put("user", user);
            o.put("pass", pass);
            o.put("domain", domain);
            o.put("root", root);
            o.put("mount", mount);
            return o;
        }

        public static Profile fromJson(JSONObject o) {
            Profile p = new Profile();
            p.id = o.optString("id", UUID.randomUUID().toString());
            p.name = o.optString("name", "");
            p.protocol = o.optString("protocol", "ftp");
            p.host = o.optString("host", "");
            p.port = o.optInt("port", "smb".equals(p.protocol) ? 445 : 2121);
            p.user = o.optString("user", "");
            p.pass = o.optString("pass", "");
            p.domain = o.optString("domain", "");
            p.root = o.optString("root", "/");
            p.mount = o.optBoolean("mount", true);
            return p;
        }

        public String fingerprint() {
            return protocol + "|" + host + "|" + port + "|" + user + "|" + pass + "|" + domain + "|" + root + "|" + mount;
        }

        public String summary() {
            String r = "ftp".equals(protocol) ? ("FTP " + host + ":" + port + "  " + root) : ("SMB " + host + ":" + port + "  " + root);
            return r;
        }
    }

    /** A local folder continuously backed up / synced with the Telegram drive. */
    public static class BackupFolder {
        public String id = UUID.randomUUID().toString();
        /** Absolute local folder path, e.g. /storage/emulated/0/DCIM/Camera. */
        public String localPath = "";
        /** Folder inside the Telegram drive, e.g. /Sync/Camera. */
        public String remotePath = "";
        /** Storage policy: "both" (two-way), "telegram" (upload only, remove local), "local" (download only, keep local). */
        public String policy = "both";
        public boolean enabled = true;
        /** Telegram account (Config.TgAccount.id) this backup uses. Empty = first linked account. */
        public String accountId = "";

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("localPath", localPath);
            o.put("remotePath", remotePath);
            o.put("policy", policy);
            o.put("enabled", enabled);
            o.put("accountId", accountId);
            return o;
        }

        public static BackupFolder fromJson(JSONObject o) {
            BackupFolder b = new BackupFolder();
            b.id = o.optString("id", UUID.randomUUID().toString());
            b.localPath = o.optString("localPath", "");
            b.remotePath = o.optString("remotePath", "");
            b.policy = o.optString("policy", "both");
            b.enabled = o.optBoolean("enabled", true);
            b.accountId = o.optString("accountId", "");
            return b;
        }
    }

    /**
     * One Telegram account linked to the app. Each account has its own api_id/api_hash,
     * its own encrypted Telegram session (SecureStore key "tg_account_<id>") and its own
     * folder name shown on the home page.
     */
    public static class TgAccount {
        public String id = UUID.randomUUID().toString();
        /** Folder name shown on the home page (Files root), e.g. "Telegram" or "Work". */
        public String folderName = "Telegram";
        public String apiId = "";
        public String apiHash = "";
        public String displayName = "";
        public String username = "";
        public String phone = "";
        public long userId = 0;
        public int dcId = 0;
        public String host = "";
        public int port = 0;
        public long linkedAt = 0;

        public boolean linked() {
            return userId > 0;
        }

        public String label() {
            if (linked()) {
                String n = (displayName == null ? "" : displayName).trim();
                if (n.isEmpty()) n = username == null || username.isEmpty() ? ("user " + userId) : ("@" + username);
                return n + (username != null && !username.isEmpty() && !n.startsWith("@") ? " (@" + username + ")" : "");
            }
            return "Not linked yet";
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("folderName", folderName);
            o.put("apiId", apiId);
            o.put("apiHash", apiHash);
            o.put("displayName", displayName);
            o.put("username", username);
            o.put("phone", phone);
            o.put("userId", userId);
            o.put("dcId", dcId);
            o.put("host", host);
            o.put("port", port);
            o.put("linkedAt", linkedAt);
            return o;
        }

        public static TgAccount fromJson(JSONObject o) {
            TgAccount a = new TgAccount();
            a.id = o.optString("id", UUID.randomUUID().toString());
            a.folderName = o.optString("folderName", "Telegram");
            a.apiId = o.optString("apiId", "");
            a.apiHash = o.optString("apiHash", "");
            a.displayName = o.optString("displayName", "");
            a.username = o.optString("username", "");
            a.phone = o.optString("phone", "");
            a.userId = o.optLong("userId", 0);
            a.dcId = o.optInt("dcId", 0);
            a.host = o.optString("host", "");
            a.port = o.optInt("port", 0);
            a.linkedAt = o.optLong("linkedAt", 0);
            return a;
        }
    }

    public List<Profile> profiles = new ArrayList<>();
    public List<ShareUser> users = new ArrayList<>();
    public List<BackupFolder> backups = new ArrayList<>();
    public List<TgAccount> tgAccounts = new ArrayList<>();

    /** Keep the foreground service and sync/upload workers running in the background. */
    public boolean backgroundEnabled = false;

    public boolean ftpEnabled = true;
    public int ftpPort = 2121;
    public boolean smbEnabled = true;
    public int smbPort = 445;
    /** S3-compatible gateway (other apps store files on Telegram through it). */
    public boolean s3Enabled = false;
    public int s3Port = 9000;
    public String s3AccessKey = "";
    public String s3SecretKey = "";

    public boolean shareLocal = false;
    public boolean shareMounts = true;
    public boolean shareTelegram = true;
    /** Show new/pending Telegram uploads in the Files list while they upload in the background. */
    public boolean showPendingUploads = true;
    public String localPath = "";
    public String deviceName = "";
    /** App theme: "auto" (follow system), "light" or "dark". */
    public String theme = "auto";

    // Legacy global API keys (kept for migration and QR payloads; each Telegram account
    // stores its own api_id/api_hash in TgAccount).
    public String apiId = "";
    public String apiHash = "";

    public TgAccount tgAccountById(String id) {
        if (id == null) return null;
        for (TgAccount a : tgAccounts) if (a.id.equals(id)) return a;
        return null;
    }

    public TgAccount tgAccountByFolder(String folderName) {
        if (folderName == null) return null;
        String n = folderName.trim();
        for (TgAccount a : tgAccounts) if (folderNameOf(a).equalsIgnoreCase(n)) return a;
        return null;
    }

    public static String folderNameOf(TgAccount a) {
        String n = a == null || a.folderName == null ? "" : a.folderName.trim();
        return n.isEmpty() ? "Telegram" : n;
    }

    public static final String[] RESERVED_FOLDERS = {"Local", "Mounts"};

    /** Returns an error message, or null when the folder name is valid for account ignoreId. */
    public String validateTgFolder(String folderName, String ignoreId) {
        String n = folderName == null ? "" : folderName.trim();
        if (n.isEmpty()) return "Enter a folder name for the home page";
        if (n.length() > 40) return "Folder name is too long (max 40 characters)";
        if (n.equals(".") || n.equals("..")) return "Invalid folder name";
        if (n.contains("/") || n.contains("\\") || n.matches(".*[:*?\"<>|].*"))
            return "Folder name cannot contain / \\ : * ? \" < > |";
        for (String r : RESERVED_FOLDERS) if (r.equalsIgnoreCase(n)) return "\"" + r + "\" is reserved";
        for (TgAccount a : tgAccounts) {
            if (a.id.equals(ignoreId)) continue;
            if (folderNameOf(a).equalsIgnoreCase(n)) return "Another Telegram account already uses this folder name";
        }
        return null;
    }

    public String uniqueTgFolder(String desired) {
        String base = desired == null || desired.trim().isEmpty() ? "Telegram" : desired.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_");
        for (String r : RESERVED_FOLDERS) if (r.equalsIgnoreCase(base)) base = base + " drive";
        String n = base;
        int i = 2;
        while (validateTgFolder(n, null) != null) n = base + " " + (i++);
        return n;
    }

    public Profile profileById(String id) {
        if (id == null) return null;
        for (Profile p : profiles) if (p.id.equals(id)) return p;
        return null;
    }

    public ShareUser userByName(String name) {
        if (name == null) return null;
        for (ShareUser u : users) if (u.username.equalsIgnoreCase(name)) return u;
        return null;
    }

    public BackupFolder backupById(String id) {
        if (id == null) return null;
        for (BackupFolder b : backups) if (b.id.equals(id)) return b;
        return null;
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            JSONArray ps = new JSONArray();
            for (Profile p : profiles) ps.put(p.toJson());
            o.put("profiles", ps);
            JSONArray us = new JSONArray();
            for (ShareUser u : users) {
                JSONObject uo = new JSONObject();
                uo.put("username", u.username);
                uo.put("salt", u.salt);
                uo.put("hash", u.hash);
                uo.put("ntHash", u.ntHash);
                uo.put("readOnly", u.readOnly);
                uo.put("allowLocal", u.allowLocal);
                uo.put("allowMounts", u.allowMounts);
                uo.put("allowTelegram", u.allowTelegram);
                us.put(uo);
            }
            o.put("users", us);
            JSONArray bs = new JSONArray();
            for (BackupFolder b : backups) bs.put(b.toJson());
            o.put("backups", bs);
            JSONArray ts = new JSONArray();
            for (TgAccount a : tgAccounts) ts.put(a.toJson());
            o.put("tgAccounts", ts);
            o.put("backgroundEnabled", backgroundEnabled);
            o.put("ftpEnabled", ftpEnabled);
            o.put("ftpPort", ftpPort);
            o.put("smbEnabled", smbEnabled);
            o.put("smbPort", smbPort);
            o.put("s3Enabled", s3Enabled);
            o.put("s3Port", s3Port);
            o.put("s3AccessKey", s3AccessKey);
            o.put("s3SecretKey", s3SecretKey);
            o.put("shareLocal", shareLocal);
            o.put("shareMounts", shareMounts);
            o.put("shareTelegram", shareTelegram);
            o.put("showPendingUploads", showPendingUploads);
            o.put("localPath", localPath);
            o.put("deviceName", deviceName);
            o.put("theme", theme);
            o.put("apiId", apiId);
            o.put("apiHash", apiHash);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static Config fromJson(JSONObject o) {
        Config c = new Config();
        JSONArray ps = o.optJSONArray("profiles");
        if (ps != null) for (int i = 0; i < ps.length(); i++) c.profiles.add(Profile.fromJson(ps.optJSONObject(i)));
        JSONArray us = o.optJSONArray("users");
        if (us != null) for (int i = 0; i < us.length(); i++) {
            JSONObject uo = us.optJSONObject(i);
            if (uo == null) continue;
            ShareUser u = new ShareUser();
            u.username = uo.optString("username", "");
            u.salt = uo.optString("salt", "");
            u.hash = uo.optString("hash", "");
            u.ntHash = uo.optString("ntHash", "");
            u.readOnly = uo.optBoolean("readOnly", false);
            u.allowLocal = uo.optBoolean("allowLocal", true);
            u.allowMounts = uo.optBoolean("allowMounts", true);
            u.allowTelegram = uo.optBoolean("allowTelegram", true);
            if (!u.username.isEmpty()) c.users.add(u);
        }
        JSONArray bs = o.optJSONArray("backups");
        if (bs != null) for (int i = 0; i < bs.length(); i++) {
            JSONObject bo = bs.optJSONObject(i);
            if (bo != null) c.backups.add(BackupFolder.fromJson(bo));
        }
        JSONArray ts = o.optJSONArray("tgAccounts");
        if (ts != null) for (int i = 0; i < ts.length(); i++) {
            JSONObject to = ts.optJSONObject(i);
            if (to != null) c.tgAccounts.add(TgAccount.fromJson(to));
        }
        c.backgroundEnabled = o.optBoolean("backgroundEnabled", false);
        c.ftpEnabled = o.optBoolean("ftpEnabled", true);
        c.ftpPort = o.optInt("ftpPort", 2121);
        c.smbEnabled = o.optBoolean("smbEnabled", true);
        c.smbPort = o.optInt("smbPort", 445);
        c.s3Enabled = o.optBoolean("s3Enabled", false);
        c.s3Port = o.optInt("s3Port", 9000);
        c.s3AccessKey = o.optString("s3AccessKey", "");
        c.s3SecretKey = o.optString("s3SecretKey", "");
        c.shareLocal = o.optBoolean("shareLocal", false);
        c.shareMounts = o.optBoolean("shareMounts", true);
        c.shareTelegram = o.optBoolean("shareTelegram", true);
        c.showPendingUploads = o.optBoolean("showPendingUploads", true);
        c.localPath = o.optString("localPath", "");
        c.deviceName = o.optString("deviceName", "");
        c.theme = o.optString("theme", "auto");
        c.apiId = o.optString("apiId", "");
        c.apiHash = o.optString("apiHash", "");
        return c;
    }

    public static Config load(Context ctx) {
        try {
            SecureStore store = new SecureStore(ctx);
            String json = store.load("config");
            Config c = json != null ? fromJson(new JSONObject(json)) : new Config();
            if (c.deviceName == null || c.deviceName.trim().isEmpty()) {
                c.deviceName = Build.MODEL == null || Build.MODEL.trim().isEmpty() ? "Android" : Build.MODEL.trim();
            }
            if (c.tgAccounts.isEmpty()) migrateLegacyTgAccount(ctx, store, c);
            if (c.s3AccessKey == null || c.s3AccessKey.trim().isEmpty() || c.s3SecretKey == null || c.s3SecretKey.trim().isEmpty()) {
                c.s3AccessKey = "td" + randomHex(8);
                c.s3SecretKey = randomHex(24);
                c.save(ctx);
            }
            return c;
        } catch (Exception e) {
            return new Config();
        }
    }

    /** Moves the old single Telegram account (global api_id/api_hash + "tg_account" session) into tgAccounts. */
    private static void migrateLegacyTgAccount(Context ctx, SecureStore store, Config c) {
        try {
            String legacy = store.load("tg_account");
            String apiId = c.apiId == null ? "" : c.apiId.trim();
            String apiHash = c.apiHash == null ? "" : c.apiHash.trim();
            if (legacy == null || apiId.isEmpty() || apiHash.isEmpty()) return;
            JSONObject o = new JSONObject(legacy);
            TgAccount a = new TgAccount();
            a.folderName = "Telegram";
            a.apiId = apiId;
            a.apiHash = apiHash;
            String fn = o.optString("firstName", "");
            String ln = o.optString("lastName", "");
            a.displayName = (fn + " " + ln).trim();
            a.username = o.optString("username", "");
            a.phone = o.optString("phone", "");
            a.userId = o.optLong("userId", 0);
            a.dcId = o.optInt("dcId", 0);
            a.host = o.optString("host", "");
            a.port = o.optInt("port", 0);
            a.linkedAt = o.optLong("linkedAt", 0);
            c.tgAccounts.add(a);
            store.save("tg_account_" + a.id, legacy);
            store.remove("tg_account");
            c.save(ctx);
        } catch (Exception ignored) { }
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return s.toString();
    }

    public void save(Context ctx) {
        try {
            new SecureStore(ctx).save("config", toJson().toString());
        } catch (Exception ignored) { }
    }
}
