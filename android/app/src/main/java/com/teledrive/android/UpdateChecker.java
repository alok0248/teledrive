package com.teledrive.android;

import android.content.Context;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Checks the public GitHub repository for a newer release and downloads the Android APK. */
public class UpdateChecker {

    public static final String REPO = "alok0248/teledrive";
    public static final String API_URL = "https://api.github.com/repos/" + REPO + "/releases/latest";
    public static final String RELEASES_URL = "https://github.com/" + REPO + "/releases";

    public interface Progress { void onProgress(long done, long total); }

    public static class Asset {
        public String name = "";
        public String url = "";
        public long size;
    }

    public static class ReleaseInfo {
        public String tag = "";
        public String version = "";
        public String pageUrl = "";
        public final List<Asset> assets = new ArrayList<>();
    }

    public static String currentVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "0.0.0" : pi.versionName;
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    /** Returns -1 when a < b, 0 when equal, 1 when a > b. Unparseable versions compare as equal. */
    public static int compareVersions(String a, String b) {
        int[] pa = parse(a), pb = parse(b);
        if (pa == null || pb == null) return 0;
        for (int i = 0; i < 3; i++) {
            if (pa[i] != pb[i]) return pa[i] < pb[i] ? -1 : 1;
        }
        return 0;
    }

    private static int[] parse(String v) {
        if (v == null) return null;
        String s = v.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        String[] parts = s.split("\\.");
        if (parts.length < 3) return null;
        try {
            int a = Integer.parseInt(parts[0].replaceAll("[^0-9].*$", ""));
            int b = Integer.parseInt(parts[1].replaceAll("[^0-9].*$", ""));
            int c = Integer.parseInt(parts[2].replaceAll("[^0-9].*$", ""));
            return new int[]{a, b, c};
        } catch (Exception e) {
            return null;
        }
    }

    public static ReleaseInfo fetchLatest() throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(API_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "TeleDrive-Android");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder body = new StringBuilder();
            if (in != null) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) body.append(line).append('\n');
                }
            }
            if (code != 200) throw new IOException("GitHub answered HTTP " + code);
            JSONObject j = new JSONObject(body.toString());
            if (j.optBoolean("draft", false) || j.optBoolean("prerelease", false)) {
                throw new IOException("Latest release is a draft or prerelease");
            }
            ReleaseInfo info = new ReleaseInfo();
            info.tag = j.optString("tag_name", "");
            info.version = info.tag.startsWith("v") || info.tag.startsWith("V") ? info.tag.substring(1) : info.tag;
            info.pageUrl = j.optString("html_url", RELEASES_URL);
            if (parse(info.tag) == null) throw new IOException("Unexpected release tag: " + info.tag);
            JSONArray arr = j.optJSONArray("assets");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.optJSONObject(i);
                    if (a == null) continue;
                    Asset asset = new Asset();
                    asset.name = a.optString("name", "");
                    asset.url = a.optString("browser_download_url", "");
                    asset.size = a.optLong("size", 0);
                    if (!asset.name.isEmpty() && !asset.url.isEmpty()) info.assets.add(asset);
                }
            }
            return info;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) { }
        }
    }

    public static Asset findApkAsset(ReleaseInfo info) {
        if (info == null) return null;
        Asset fallback = null;
        for (Asset a : info.assets) {
            String n = a.name.toLowerCase(Locale.ROOT);
            if (!n.endsWith(".apk")) continue;
            if (n.contains("android")) return a;
            if (fallback == null) fallback = a;
        }
        return fallback;
    }

    public static File download(Asset asset, File destFile, Progress progress) throws IOException {
        HttpURLConnection conn = null;
        try {
            if (destFile.getParentFile() != null && !destFile.getParentFile().exists()) destFile.getParentFile().mkdirs();
            URL url = new URL(asset.url);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "TeleDrive-Android");
            conn.setRequestProperty("Accept", "application/octet-stream");
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("Download failed (HTTP " + code + ")");
            long total = conn.getContentLengthLong();
            if (total <= 0) total = asset.size;
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(destFile)) {
                byte[] buf = new byte[64 * 1024];
                long done = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (progress != null) progress.onProgress(done, total);
                }
                out.flush();
                if (done == 0) throw new IOException("Downloaded file is empty");
            }
            return destFile;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) { }
        }
    }
}
