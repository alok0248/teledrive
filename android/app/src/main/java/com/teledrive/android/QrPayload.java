package com.teledrive.android;

import org.json.JSONObject;

import java.net.URLDecoder;
import java.util.Locale;

/**
 * QR login payloads. Two shapes are supported:
 *   {"teledrive":1,"type":"profile", name, protocol, host, port, user, pass, domain, root, apiId, apiHash}
 *   {"teledrive":1,"type":"server",  name, host, ftpPort, smbPort, user, pass, smbShare}
 * plus convenience URIs: ftp://user:pass@host:port/root and smb://[domain;]user:pass@host:port/share/path
 */
public class QrPayload {

    public static class Data {
        public String type = "profile";
        public String name = "";
        public String protocol = "ftp";
        public String host = "";
        public int port;
        public String user = "";
        public String pass = "";
        public String domain = "";
        public String root = "/";
        public int ftpPort;
        public int smbPort;
        public String smbShare = "Mounts";
        public String apiId = "";
        public String apiHash = "";
    }

    public static String buildProfile(Config.Profile p, Config cfg) {
        try {
            JSONObject o = new JSONObject();
            o.put("teledrive", 1);
            o.put("type", "profile");
            o.put("name", p.name == null ? "" : p.name);
            o.put("protocol", p.protocol == null ? "ftp" : p.protocol);
            o.put("host", p.host == null ? "" : p.host);
            o.put("port", p.port);
            o.put("user", p.user == null ? "" : p.user);
            o.put("pass", p.pass == null ? "" : p.pass);
            o.put("domain", p.domain == null ? "" : p.domain);
            o.put("root", p.root == null ? "/" : p.root);
            if (cfg != null) {
                if (cfg.apiId != null && !cfg.apiId.isEmpty()) o.put("apiId", cfg.apiId);
                if (cfg.apiHash != null && !cfg.apiHash.isEmpty()) o.put("apiHash", cfg.apiHash);
            }
            return o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static String buildServer(String name, String host, int ftpPort, int smbPort, String user, String pass, String smbShare) {
        try {
            JSONObject o = new JSONObject();
            o.put("teledrive", 1);
            o.put("type", "server");
            o.put("name", name == null ? "" : name);
            o.put("host", host == null ? "" : host);
            o.put("ftpPort", ftpPort);
            o.put("smbPort", smbPort);
            o.put("user", user == null ? "" : user);
            o.put("pass", pass == null ? "" : pass);
            o.put("smbShare", smbShare == null || smbShare.isEmpty() ? "Mounts" : smbShare);
            return o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static Data parse(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty()) return null;
        if (t.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(t);
                Data d = new Data();
                d.type = o.optString("type", "profile");
                d.name = o.optString("name", "");
                d.protocol = o.optString("protocol", "ftp").toLowerCase(Locale.US);
                d.host = o.optString("host", "");
                d.port = o.optInt("port", 0);
                d.user = o.optString("user", "");
                d.pass = o.optString("pass", "");
                d.domain = o.optString("domain", "");
                d.root = o.optString("root", "/");
                d.ftpPort = o.optInt("ftpPort", 0);
                d.smbPort = o.optInt("smbPort", 0);
                d.smbShare = o.optString("smbShare", "Mounts");
                d.apiId = o.optString("apiId", "");
                d.apiHash = o.optString("apiHash", "");
                if (d.host.isEmpty()) return null;
                return d;
            } catch (Exception e) {
                return null;
            }
        }
        try {
            if (t.toLowerCase(Locale.US).startsWith("ftp://") || t.toLowerCase(Locale.US).startsWith("smb://")) {
                boolean smb = t.toLowerCase(Locale.US).startsWith("smb://");
                java.net.URI u = new java.net.URI(t);
                Data d = new Data();
                d.type = "profile";
                d.protocol = smb ? "smb" : "ftp";
                d.host = u.getHost() == null ? "" : u.getHost();
                d.port = u.getPort() > 0 ? u.getPort() : (smb ? 445 : 2121);
                String ui = u.getRawUserInfo();
                d.user = "";
                d.pass = "";
                d.domain = "";
                if (ui != null) {
                    String dec = URLDecoder.decode(ui, "UTF-8");
                    int semi = smb ? dec.indexOf(';') : -1;
                    if (semi >= 0) { d.domain = dec.substring(0, semi); dec = dec.substring(semi + 1); }
                    int colon = dec.indexOf(':');
                    if (colon >= 0) { d.user = dec.substring(0, colon); d.pass = dec.substring(colon + 1); }
                    else d.user = dec;
                }
                String path = u.getPath();
                if (path == null || path.isEmpty()) path = smb ? "Mounts" : "/";
                d.root = path;
                d.name = d.host;
                if (d.host.isEmpty()) return null;
                return d;
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    public static Config.Profile toProfile(Data d) {
        if (d == null || d.host == null || d.host.isEmpty()) return null;
        Config.Profile p = new Config.Profile();
        boolean smb = "smb".equalsIgnoreCase(d.protocol);
        p.protocol = smb ? "smb" : "ftp";
        p.host = d.host;
        p.port = d.port > 0 ? d.port : (smb ? 445 : 2121);
        p.user = d.user == null ? "" : d.user;
        p.pass = d.pass == null ? "" : d.pass;
        p.domain = d.domain == null ? "" : d.domain;
        p.root = d.root == null || d.root.isEmpty() ? (smb ? "Mounts" : "/") : d.root;
        p.name = d.name == null || d.name.isEmpty() ? d.host : d.name;
        p.mount = true;
        return p;
    }

    /** Applies a scanned payload to the config. Returns a short description of what was added. */
    public static String apply(Config cfg, Data d) {
        if (d == null || d.host.isEmpty()) return null;
        if (d.apiId != null && !d.apiId.isEmpty()) cfg.apiId = d.apiId;
        if (d.apiHash != null && !d.apiHash.isEmpty()) cfg.apiHash = d.apiHash;
        if (cfg.tgAccounts.isEmpty() && d.apiId != null && !d.apiId.isEmpty() && d.apiHash != null && !d.apiHash.isEmpty()) {
            Config.TgAccount ta = new Config.TgAccount();
            ta.folderName = "Telegram";
            ta.apiId = d.apiId;
            ta.apiHash = d.apiHash;
            cfg.tgAccounts.add(ta);
        }
        if ("server".equalsIgnoreCase(d.type)) {
            String base = d.name == null || d.name.isEmpty() ? d.host : d.name;
            int added = 0;
            if (d.ftpPort > 0) {
                Config.Profile p = new Config.Profile();
                p.name = base + " (FTP)";
                p.protocol = "ftp";
                p.host = d.host;
                p.port = d.ftpPort;
                p.user = d.user == null ? "" : d.user;
                p.pass = d.pass == null ? "" : d.pass;
                p.root = "/";
                p.mount = true;
                cfg.profiles.add(p);
                added++;
            }
            if (d.smbPort > 0) {
                Config.Profile p = new Config.Profile();
                p.name = base + " (SMB)";
                p.protocol = "smb";
                p.host = d.host;
                p.port = d.smbPort;
                p.user = d.user == null ? "" : d.user;
                p.pass = d.pass == null ? "" : d.pass;
                p.root = d.smbShare == null || d.smbShare.isEmpty() ? "Mounts" : d.smbShare;
                p.mount = true;
                cfg.profiles.add(p);
                added++;
            }
            return added > 0 ? ("Added " + added + " profile(s) from server QR") : null;
        }
        Config.Profile p = toProfile(d);
        if (p == null) return null;
        cfg.profiles.add(p);
        return "Added profile \"" + p.name + "\"";
    }
}
