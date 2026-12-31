package com.teledrive.android.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Per-user view of a Vfs: hides forbidden roots and blocks writes for read-only accounts. */
public class ScopedVfs implements Vfs {

    private final Vfs base;
    private final boolean readOnly;
    private final boolean allowLocal;
    private final boolean allowMounts;
    private final boolean allowTelegram;
    private final Set<String> telegramRoots = new HashSet<>();

    public ScopedVfs(Vfs base, boolean readOnly, boolean allowLocal, boolean allowMounts, boolean allowTelegram) {
        this(base, readOnly, allowLocal, allowMounts, allowTelegram, Collections.singleton("Telegram"));
    }

    public ScopedVfs(Vfs base, boolean readOnly, boolean allowLocal, boolean allowMounts, boolean allowTelegram,
                     Set<String> telegramFolders) {
        this.base = base;
        this.readOnly = readOnly;
        this.allowLocal = allowLocal;
        this.allowMounts = allowMounts;
        this.allowTelegram = allowTelegram;
        if (telegramFolders != null) for (String n : telegramFolders) if (n != null) this.telegramRoots.add(n.toLowerCase(java.util.Locale.ROOT));
    }

    public boolean isReadOnly() { return readOnly; }
    public boolean allowLocal() { return allowLocal; }
    public boolean allowMounts() { return allowMounts; }
    public boolean allowTelegram() { return allowTelegram; }

    private boolean isTelegramRoot(String name) {
        return name != null && telegramRoots.contains(name.toLowerCase(java.util.Locale.ROOT));
    }

    private void checkRead(String path) throws IOException {
        String n = Vfs.norm(path);
        String first = n.equals("/") ? "" : n.substring(1).split("/")[0];
        if (first.equalsIgnoreCase("Local") && !allowLocal) throw new Vfs.NotFound(path);
        if (first.equalsIgnoreCase("Mounts") && !allowMounts) throw new Vfs.NotFound(path);
        if (isTelegramRoot(first) && !allowTelegram) throw new Vfs.NotFound(path);
    }

    /** True when the user is allowed to read this path (used by the sharing servers). */
    public boolean canReadPath(String path) {
        try {
            checkRead(path);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void checkWrite(String path) throws IOException {
        if (readOnly) throw new Vfs.Denied("Read-only account");
        checkRead(path);
    }

    @Override
    public Entry stat(String path) throws IOException {
        checkRead(path);
        return base.stat(path);
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        checkRead(path);
        List<Entry> list = base.list(path);
        if (Vfs.norm(path).equals("/")) {
            List<Entry> out = new ArrayList<>();
            for (Entry e : list) {
                if (e.name.equalsIgnoreCase("Local") && !allowLocal) continue;
                if (e.name.equalsIgnoreCase("Mounts") && !allowMounts) continue;
                if (isTelegramRoot(e.name) && !allowTelegram) continue;
                out.add(e);
            }
            return out;
        }
        return list;
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        checkRead(path);
        return base.openRead(path, offset);
    }

    @Override
    public void put(String path, File localFile) throws IOException {
        checkWrite(path);
        base.put(path, localFile);
    }

    @Override
    public void mkdir(String path) throws IOException {
        checkWrite(path);
        base.mkdir(path);
    }

    @Override
    public void delete(String path) throws IOException {
        checkWrite(path);
        base.delete(path);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        checkWrite(from);
        checkWrite(to);
        base.rename(from, to);
    }

    @Override
    public File localFile(String path) {
        try {
            checkRead(path);
        } catch (IOException e) {
            return null;
        }
        return base.localFile(path);
    }
}
