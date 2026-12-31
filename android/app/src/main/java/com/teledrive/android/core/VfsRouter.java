package com.teledrive.android.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Top-level layout of everything TeleDrive shares:
 *   /Local/...          the phone's local shared folder (if local sharing is on)
 *   /<folder>/...       one folder per linked Telegram account (default name "Telegram")
 *   /Mounts/<name>/...  mounted remote drives (FTP / SMB)
 */
public class VfsRouter implements Vfs {

    private final Vfs local;                       // may be null
    private final Map<String, Vfs> telegrams = new LinkedHashMap<>();
    private final Map<String, Vfs> mounts = new LinkedHashMap<>();

    public VfsRouter(Vfs local) {
        this.local = local;
    }

    /** Backwards-compatible helper: adds a Telegram drive under the folder name "Telegram". */
    public synchronized void setTelegram(Vfs fs) { addTelegram("Telegram", fs); }

    public synchronized void addTelegram(String folderName, Vfs fs) {
        if (fs == null) return;
        String n = folderName == null ? "" : folderName.trim();
        if (n.isEmpty()) n = "Telegram";
        if (n.equalsIgnoreCase("Local") || n.equalsIgnoreCase("Mounts")) n = n + " drive";
        String existing = telegramKeyIgnoreCase(n);
        if (existing != null && !existing.equals(n)) telegrams.remove(existing);
        telegrams.put(n, fs);
    }

    public synchronized boolean hasTelegram() { return !telegrams.isEmpty(); }

    public synchronized Vfs telegram() { return telegrams.isEmpty() ? null : telegrams.values().iterator().next(); }

    public synchronized Set<String> telegramRootNames() { return new LinkedHashSet<>(telegrams.keySet()); }

    private synchronized String telegramKeyIgnoreCase(String name) {
        if (name == null) return null;
        for (String k : telegrams.keySet()) if (k.equalsIgnoreCase(name)) return k;
        return null;
    }

    public synchronized void addMount(String name, Vfs fs) {
        if (name == null || name.trim().isEmpty()) return;
        String n = name.trim();
        if (n.equalsIgnoreCase("Local")) n = n + " drive";
        mounts.put(n, fs);
    }

    public synchronized void clearMounts() { mounts.clear(); }
    public synchronized boolean hasLocal() { return local != null; }
    public synchronized int mountCount() { return mounts.size(); }
    public synchronized Vfs local() { return local; }

    public ScopedVfs forUser(ShareUser u) {
        return new ScopedVfs(this, u.readOnly, u.allowLocal, u.allowMounts, u.allowTelegram, telegramRootNames());
    }

    /** Resolves a path to [backend, innerPath]; returns null for the virtual roots. */
    private Object[] target(String path) throws IOException {
        String n = Vfs.norm(path);
        if (n.equals("/")) return null;
        String[] segs = n.substring(1).split("/");
        String first = segs[0];
        if (first.equalsIgnoreCase("Local")) {
            if (local == null) throw new Vfs.NotFound(path);
            String inner = segs.length == 1 ? "/" : n.substring(1 + first.length());
            return new Object[]{local, Vfs.norm(inner)};
        }
        if (first.equalsIgnoreCase("Mounts")) {
            if (segs.length < 2) return null;
            String name = null;
            for (String k : mounts.keySet()) {
                if (k.equalsIgnoreCase(segs[1])) { name = k; break; }
            }
            if (name == null) throw new Vfs.NotFound(path);
            String inner = segs.length == 2 ? "/" : n.substring(("Mounts/" + segs[1]).length() + 1);
            return new Object[]{mounts.get(name), Vfs.norm(inner)};
        }
        String tgKey = telegramKeyIgnoreCase(first);
        if (tgKey != null) {
            String inner = segs.length == 1 ? "/" : n.substring(1 + first.length());
            return new Object[]{telegrams.get(tgKey), Vfs.norm(inner)};
        }
        throw new Vfs.NotFound(path);
    }

    @Override
    public Entry stat(String path) throws IOException {
        String n = Vfs.norm(path);
        if (n.equals("/")) return new Entry("/", true, 0, System.currentTimeMillis());
        String[] segs = n.substring(1).split("/");
        String first = segs[0];
        if (first.equalsIgnoreCase("Local")) {
            if (local == null) throw new Vfs.NotFound(path);
            if (segs.length == 1) return new Entry("Local", true, 0, System.currentTimeMillis());
        }
        if (first.equalsIgnoreCase("Mounts")) {
            if (segs.length == 1) return new Entry("Mounts", true, 0, System.currentTimeMillis());
            if (segs.length == 2) {
                for (String k : mounts.keySet()) if (k.equalsIgnoreCase(segs[1])) return new Entry(k, true, 0, System.currentTimeMillis());
                throw new Vfs.NotFound(path);
            }
        }
        String tgKey = telegramKeyIgnoreCase(first);
        if (tgKey != null && segs.length == 1) {
            return new Entry(tgKey, true, 0, System.currentTimeMillis());
        }
        Object[] t = target(n);
        if (t == null) throw new Vfs.NotFound(path);
        Entry e = ((Vfs) t[0]).stat((String) t[1]);
        e.name = Vfs.base(n);
        return e;
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        String n = Vfs.norm(path);
        List<Entry> out = new ArrayList<>();
        if (n.equals("/")) {
            if (local != null) out.add(new Entry("Local", true, 0, System.currentTimeMillis()));
            for (String k : telegrams.keySet()) out.add(new Entry(k, true, 0, System.currentTimeMillis()));
            if (!mounts.isEmpty()) out.add(new Entry("Mounts", true, 0, System.currentTimeMillis()));
            return out;
        }
        String[] segs = n.substring(1).split("/");
        String first = segs[0];
        if (first.equalsIgnoreCase("Local") && segs.length == 1) {
            if (local == null) throw new Vfs.NotFound(path);
            return local.list("/");
        }
        if (first.equalsIgnoreCase("Mounts") && segs.length == 1) {
            for (String k : mounts.keySet()) out.add(new Entry(k, true, 0, System.currentTimeMillis()));
            return out;
        }
        String tgKey = telegramKeyIgnoreCase(first);
        if (tgKey != null && segs.length == 1) {
            return telegrams.get(tgKey).list("/");
        }
        Object[] t = target(n);
        if (t == null) throw new Vfs.NotFound(path);
        return ((Vfs) t[0]).list((String) t[1]);
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        Object[] t = target(path);
        if (t == null) throw new Vfs.NotFound(path);
        return ((Vfs) t[0]).openRead((String) t[1], offset);
    }

    @Override
    public void put(String path, File localFile) throws IOException {
        Object[] t = target(path);
        if (t == null) throw new Vfs.Denied("Cannot write to a virtual folder");
        ((Vfs) t[0]).put((String) t[1], localFile);
    }

    @Override
    public void mkdir(String path) throws IOException {
        Object[] t = target(path);
        if (t == null) throw new Vfs.Denied("Cannot create that folder");
        ((Vfs) t[0]).mkdir((String) t[1]);
    }

    @Override
    public void delete(String path) throws IOException {
        Object[] t = target(path);
        if (t == null) throw new Vfs.Denied("Cannot delete that folder");
        ((Vfs) t[0]).delete((String) t[1]);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        Object[] a = target(from);
        Object[] b = target(to);
        if (a == null || b == null) throw new Vfs.Denied("Cannot rename that folder");
        if (a[0] != b[0]) throw new IOException("Cannot move between different shares");
        ((Vfs) a[0]).rename((String) a[1], (String) b[1]);
    }

    @Override
    public File localFile(String path) {
        try {
            Object[] t = target(path);
            if (t == null) return null;
            return ((Vfs) t[0]).localFile((String) t[1]);
        } catch (IOException e) {
            return null;
        }
    }

    /** Internal helper for callers that need to normalize a folder name the same way. */
    public static String simpleName(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
