package com.teledrive.android;

import com.teledrive.android.core.Vfs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Remote drive mounted over FTP (e.g. a PC running TeleDrive, or any FTP server). */
public class FtpRemote implements Vfs {

    private final String host;
    private final int port;
    private final String user;
    private final String pass;
    private final String base;
    private final Object lock = new Object();
    private FtpClient ftp;

    public FtpRemote(Config.Profile p) {
        this.host = p.host == null ? "" : p.host.trim();
        this.port = p.port > 0 ? p.port : 2121;
        this.user = p.user == null ? "" : p.user;
        this.pass = p.pass == null ? "" : p.pass;
        String r = p.root == null ? "/" : p.root.trim();
        if (!r.startsWith("/")) r = "/" + r;
        while (r.length() > 1 && r.endsWith("/")) r = r.substring(0, r.length() - 1);
        this.base = r.isEmpty() ? "/" : r;
    }

    private FtpClient client() throws IOException {
        if (ftp != null && ftp.isConnected()) return ftp;
        drop();
        FtpClient c = new FtpClient();
        c.connect(host, port);
        c.login(user, pass);
        ftp = c;
        return c;
    }

    private void drop() {
        if (ftp != null) {
            try { ftp.close(); } catch (Exception ignored) { }
            ftp = null;
        }
    }

    private String remote(String path) throws Vfs.Denied {
        String n = Vfs.norm(path);
        if (n.contains("..")) throw new Vfs.Denied("Invalid path");
        if (base.equals("/")) return n;
        return n.equals("/") ? base : base + n;
    }

    @Override
    public Entry stat(String path) throws IOException {
        String r = remote(path);
        synchronized (lock) {
            FtpClient c = client();
            if (r.equals("/") || r.equals(base)) {
                try { c.list(r); } catch (IOException e) { drop(); throw new Vfs.NotFound(path); }
                return new Entry(Vfs.base(path), true, 0, System.currentTimeMillis());
            }
            try {
                c.list(r);
                return new Entry(Vfs.base(path), true, 0, System.currentTimeMillis());
            } catch (IOException notDir) {
                if (!c.isConnected()) drop();
            }
            try {
                long size = c.size(r);
                return new Entry(Vfs.base(path), false, size, 0);
            } catch (IOException e) {
                drop();
                throw new Vfs.NotFound(path);
            }
        }
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        String r = remote(path);
        synchronized (lock) {
            try {
                FtpClient c = client();
                List<FtpClient.Entry> src = c.list(r);
                List<Entry> out = new ArrayList<>();
                for (FtpClient.Entry e : src) out.add(new Entry(e.name, e.dir, e.dir ? 0 : e.size, e.mtime));
                return out;
            } catch (Vfs.NotFound nf) {
                throw nf;
            } catch (IOException e) {
                drop();
                throw new Vfs.NotFound(path);
            }
        }
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        String r = remote(path);
        final FtpClient c = new FtpClient();
        c.connect(host, port);
        c.login(user, pass);
        try {
            final InputStream in = c.openStream(r, offset);
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try { super.close(); } catch (IOException ignored) { }
                    try { c.close(); } catch (Exception ignored) { }
                }
            };
        } catch (IOException e) {
            try { c.close(); } catch (Exception ignored) { }
            if (e.getMessage() != null && e.getMessage().contains("File not found")) throw new Vfs.NotFound(path);
            throw e;
        }
    }

    @Override
    public void put(String path, File localFile) throws IOException {
        String r = remote(path);
        synchronized (lock) {
            try {
                FtpClient c = client();
                try (InputStream in = new FileInputStream(localFile)) {
                    c.upload(r, in, localFile.length(), null);
                }
            } catch (IOException e) {
                drop();
                throw e;
            }
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        String r = remote(path);
        synchronized (lock) {
            try {
                client().mkdir(r);
            } catch (IOException e) {
                drop();
                throw e;
            }
        }
    }

    @Override
    public void delete(String path) throws IOException {
        String r = remote(path);
        synchronized (lock) {
            try {
                FtpClient c = client();
                boolean dir;
                try { c.list(r); dir = true; } catch (IOException e) { dir = false; }
                if (dir) c.deleteDir(r); else c.deleteFile(r);
            } catch (IOException e) {
                drop();
                throw e;
            }
        }
    }

    @Override
    public void rename(String from, String to) throws IOException {
        String a = remote(from), b = remote(to);
        synchronized (lock) {
            try {
                client().rename(a, b);
            } catch (IOException e) {
                drop();
                throw e;
            }
        }
    }

    @Override
    public File localFile(String path) {
        return null;
    }
}
