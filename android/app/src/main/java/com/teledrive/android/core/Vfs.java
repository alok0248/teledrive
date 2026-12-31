package com.teledrive.android.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Virtual filesystem shared by the phone's FTP server, SMB server and the Android
 * DocumentsProvider. Paths always look like "/Local/Docs/a.txt" or "/Mounts/PC/file.bin".
 */
public interface Vfs {

    class Entry {
        public String name;
        public boolean dir;
        public long size;
        public long mtime;

        public Entry() { }

        public Entry(String name, boolean dir, long size, long mtime) {
            this.name = name;
            this.dir = dir;
            this.size = size;
            this.mtime = mtime;
        }
    }

    /** The path does not exist. */
    class NotFound extends IOException {
        public NotFound(String m) { super(m); }
    }

    /** The user is not allowed to do this (read-only account or forbidden subtree). */
    class Denied extends IOException {
        public Denied(String m) { super(m); }
    }

    Entry stat(String path) throws IOException;

    List<Entry> list(String path) throws IOException;

    /** Opens path for reading from byte offset. The caller closes the stream. */
    InputStream openRead(String path, long offset) throws IOException;

    /** Replaces (or creates) path with the content of localFile. The caller deletes localFile afterwards. */
    void put(String path, File localFile) throws IOException;

    void mkdir(String path) throws IOException;

    /** Deletes a file or a folder (recursively). */
    void delete(String path) throws IOException;

    void rename(String from, String to) throws IOException;

    /** Returns the real file when path lives on local storage, otherwise null. */
    File localFile(String path);

    /** Canonical form: leading slash, no trailing slash, ".." collapsed. */
    static String norm(String p) {
        String s = String.valueOf(p == null ? "/" : p).replace('\\', '/');
        java.util.ArrayList<String> segs = new java.util.ArrayList<>();
        for (String seg : s.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) { if (!segs.isEmpty()) segs.remove(segs.size() - 1); continue; }
            segs.add(seg);
        }
        if (segs.isEmpty()) return "/";
        StringBuilder b = new StringBuilder();
        for (String seg : segs) b.append('/').append(seg);
        return b.toString();
    }

    static String join(String dir, String name) {
        String n = norm(dir);
        return n.equals("/") ? "/" + name : n + "/" + name;
    }

    static String parent(String path) {
        String n = norm(path);
        int i = n.lastIndexOf('/');
        return i <= 0 ? "/" : n.substring(0, i);
    }

    static String base(String path) {
        String n = norm(path);
        return n.substring(n.lastIndexOf('/') + 1);
    }
}
