package com.teledrive.android.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** Vfs backed by a real directory on the device (the "Local" share). */
public class LocalVfs implements Vfs {

    private final File root;

    public LocalVfs(File root) {
        this.root = root;
    }

    public File root() { return root; }

    private File resolve(String path) throws IOException {
        String n = Vfs.norm(path);
        File f = root;
        if (!n.equals("/")) {
            for (String seg : n.substring(1).split("/")) {
                if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.indexOf('\0') >= 0) {
                    throw new Vfs.Denied("Invalid path");
                }
                f = new File(f, seg);
            }
        }
        // never leave the root through symlinks / weird paths
        String rootPath = root.getCanonicalPath();
        String target = f.getCanonicalPath();
        if (!target.equals(rootPath) && !target.startsWith(rootPath + File.separator)) {
            throw new Vfs.Denied("Path outside the shared folder");
        }
        return f;
    }

    @Override
    public Entry stat(String path) throws IOException {
        File f = resolve(path);
        if (!f.exists()) throw new Vfs.NotFound(path);
        boolean dir = f.isDirectory();
        return new Entry(Vfs.base(path), dir, dir ? 0 : f.length(), f.lastModified());
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        File f = resolve(path);
        if (!f.exists()) throw new Vfs.NotFound(path);
        if (!f.isDirectory()) throw new IOException("Not a folder");
        File[] files = f.listFiles();
        List<Entry> out = new ArrayList<>();
        if (files != null) {
            for (File c : files) {
                boolean dir = c.isDirectory();
                out.add(new Entry(c.getName(), dir, dir ? 0 : c.length(), c.lastModified()));
            }
        }
        return out;
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        File f = resolve(path);
        if (!f.exists() || f.isDirectory()) throw new Vfs.NotFound(path);
        FileInputStream in = new FileInputStream(f);
        skipFully(in, offset);
        return in;
    }

    @Override
    public void put(String path, File localFile) throws IOException {
        File dst = resolve(path);
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create folder");
        if (dst.isDirectory()) throw new IOException("Destination is a folder");
        try (InputStream in = new FileInputStream(localFile); OutputStream out = new FileOutputStream(dst, false)) {
            copy(in, out);
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        File f = resolve(path);
        if (!f.exists() && !f.mkdirs()) throw new IOException("Cannot create folder");
    }

    @Override
    public void delete(String path) throws IOException {
        File f = resolve(path);
        if (!f.exists()) throw new Vfs.NotFound(path);
        if (f.equals(root)) throw new Vfs.Denied("Cannot delete the shared root");
        deleteRecursive(f);
    }

    private static void deleteRecursive(File f) throws IOException {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        if (!f.delete()) throw new IOException("Could not delete " + f.getName());
    }

    @Override
    public void rename(String from, String to) throws IOException {
        File a = resolve(from);
        File b = resolve(to);
        if (!a.exists()) throw new Vfs.NotFound(from);
        File parent = b.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create folder");
        if (a.renameTo(b)) return;
        // fall back to copy + delete (covers cross-volume moves)
        if (a.isDirectory()) throw new IOException("Could not move folder");
        put(to, a);
        if (!a.delete()) throw new IOException("Could not remove the old file");
    }

    @Override
    public File localFile(String path) {
        try {
            File f = resolve(path);
            return f.exists() && !f.isDirectory() ? f : null;
        } catch (IOException e) {
            return null;
        }
    }

    public static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) {
                if (in.read() < 0) break;
                s = 1;
            }
            left -= s;
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }
}
