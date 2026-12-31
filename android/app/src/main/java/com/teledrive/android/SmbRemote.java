package com.teledrive.android;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.teledrive.android.core.LocalVfs;
import com.teledrive.android.core.Vfs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/** Remote drive mounted over SMB2/3 using the smbj client library. */
public class SmbRemote implements Vfs {

    private final String host;
    private final int port;
    private final String user;
    private final String pass;
    private final String domain;
    private final String shareName;
    private final String basePath;
    private final Object lock = new Object();
    private SMBClient client;
    private Connection conn;
    private Session session;
    private DiskShare share;

    public SmbRemote(Config.Profile p) {
        this.host = p.host == null ? "" : p.host.trim();
        this.port = p.port > 0 ? p.port : 445;
        this.user = p.user == null ? "" : p.user;
        this.pass = p.pass == null ? "" : p.pass;
        this.domain = p.domain == null ? "" : p.domain;
        String root = p.root == null ? "" : p.root.trim();
        while (root.startsWith("/")) root = root.substring(1);
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        if (root.isEmpty()) root = "Mounts";
        int i = root.indexOf('/');
        if (i < 0) { shareName = root; basePath = ""; }
        else { shareName = root.substring(0, i); basePath = root.substring(i + 1); }
    }

    private DiskShare share() throws IOException {
        synchronized (lock) {
            if (conn != null && conn.isConnected() && share != null) return share;
            closeQuiet();
            try {
                client = new SMBClient(SmbConfig.builder().withSigningRequired(false).build());
                conn = client.connect(host, port);
                AuthenticationContext ac = new AuthenticationContext(user, pass.toCharArray(), domain);
                session = conn.authenticate(ac);
                share = (DiskShare) session.connectShare(shareName);
                return share;
            } catch (Exception e) {
                closeQuiet();
                throw new IOException("SMB connect failed: " + clean(e.getMessage()), e);
            }
        }
    }

    private void closeQuiet() {
        try { if (share != null) share.close(); } catch (Exception ignored) { }
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        try { if (conn != null) conn.close(); } catch (Exception ignored) { }
        share = null;
        session = null;
        conn = null;
    }

    private void drop() {
        synchronized (lock) { closeQuiet(); }
    }

    private String srel(String path) throws Vfs.Denied {
        String n = Vfs.norm(path);
        if (n.contains("..")) throw new Vfs.Denied("Invalid path");
        String rel = n.equals("/") ? "" : n.substring(1);
        if (basePath.isEmpty()) return rel;
        return rel.isEmpty() ? basePath : basePath + "/" + rel;
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\n', ' ');
    }

    private static boolean isNotFound(Exception e) {
        String m = e.getMessage();
        return m != null && (m.contains("STATUS_OBJECT_NAME_NOT_FOUND") || m.contains("STATUS_OBJECT_PATH_NOT_FOUND") || m.contains("STATUS_NO_SUCH_FILE"));
    }

    private static IOException mapErr(String op, Exception e, String path) {
        if (isNotFound(e)) return new Vfs.NotFound(path);
        if (e instanceof IOException && e.getMessage() != null && e.getMessage().startsWith("SMB ")) return (IOException) e;
        return new IOException("SMB " + op + " failed: " + clean(e.getMessage()), e);
    }

    @Override
    public Entry stat(String path) throws IOException {
        String rel = srel(path);
        if (rel.isEmpty()) return new Entry(Vfs.base(path), true, 0, 0);
        try {
            DiskShare sh = share();
            FileAllInformation fi = sh.getFileInformation(rel);
            long attrs = fi.getBasicInformation().getFileAttributes();
            boolean dir = (attrs & 0x10) != 0;
            long size = dir ? 0 : fi.getStandardInformation().getEndOfFile();
            long mtime = fi.getBasicInformation().getLastWriteTime() != null
                    ? fi.getBasicInformation().getLastWriteTime().toEpochMillis() : 0;
            return new Entry(Vfs.base(path), dir, size, mtime);
        } catch (Exception e) {
            if (!isNotFound(e)) drop();
            throw new Vfs.NotFound(path);
        }
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        String rel = srel(path);
        List<Entry> out = new ArrayList<>();
        try {
            DiskShare sh = share();
            List<FileIdBothDirectoryInformation> entries = sh.list(rel);
            for (FileIdBothDirectoryInformation e : entries) {
                String n = e.getFileName();
                if (n == null || n.equals(".") || n.equals("..")) continue;
                boolean dir = (e.getFileAttributes() & 0x10) != 0;
                long mtime = e.getLastWriteTime() != null ? e.getLastWriteTime().toEpochMillis() : 0;
                out.add(new Entry(n, dir, dir ? 0 : e.getEndOfFile(), mtime));
            }
            return out;
        } catch (Exception e) {
            if (!isNotFound(e)) drop();
            throw mapErr("list", e, path);
        }
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        String rel = srel(path);
        final com.hierynomus.smbj.share.File f;
        try {
            f = share().openFile(rel,
                    EnumSet.of(AccessMask.GENERIC_READ), null,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                    SMB2CreateDisposition.FILE_OPEN, null);
        } catch (Exception e) {
            throw mapErr("open", e, path);
        }
        try {
            InputStream in = f.getInputStream();
            if (offset > 0) LocalVfs.skipFully(in, offset);
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try { super.close(); } catch (IOException ignored) { }
                    try { f.close(); } catch (Exception ignored) { }
                }
            };
        } catch (Exception e) {
            try { f.close(); } catch (Exception ignored) { }
            throw mapErr("open", e, path);
        }
    }

    @Override
    public void put(String path, File localFile) throws IOException {
        String rel = srel(path);
        com.hierynomus.smbj.share.File f = null;
        try {
            f = share().openFile(rel,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ), null,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                    SMB2CreateDisposition.FILE_OVERWRITE_IF, null);
            OutputStream os = f.getOutputStream();
            try (InputStream in = new FileInputStream(localFile)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            os.flush();
            os.close();
            f.close();
        } catch (Exception e) {
            if (f != null) try { f.close(); } catch (Exception ignored) { }
            throw mapErr("write", e, path);
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        String rel = srel(path);
        try {
            share().mkdir(rel);
        } catch (Exception e) {
            throw mapErr("mkdir", e, path);
        }
    }

    @Override
    public void delete(String path) throws IOException {
        String rel = srel(path);
        if (rel.isEmpty()) throw new Vfs.Denied("Cannot delete the root");
        try {
            DiskShare sh = share();
            boolean dir;
            try {
                FileAllInformation fi = sh.getFileInformation(rel);
                dir = (fi.getBasicInformation().getFileAttributes() & 0x10) != 0;
            } catch (Exception e) {
                throw e;
            }
            if (dir) sh.rmdir(rel, true); else sh.rm(rel);
        } catch (Exception e) {
            throw mapErr("delete", e, path);
        }
    }

    @Override
    public void rename(String from, String to) throws IOException {
        String a = srel(from), b = srel(to);
        if (a.isEmpty() || b.isEmpty()) throw new Vfs.Denied("Cannot rename the root");
        try {
            DiskShare sh = share();
            boolean dir = false;
            try {
                FileAllInformation fi = sh.getFileInformation(a);
                dir = (fi.getBasicInformation().getFileAttributes() & 0x10) != 0;
            } catch (Exception ignored) { }
            if (dir) {
                com.hierynomus.smbj.share.Directory d = sh.openDirectory(a,
                        EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ), null,
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                        SMB2CreateDisposition.FILE_OPEN, null);
                try { d.rename(b, true); } finally { d.close(); }
            } else {
                com.hierynomus.smbj.share.File f = sh.openFile(a,
                        EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ), null,
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                        SMB2CreateDisposition.FILE_OPEN, null);
                try { f.rename(b, true); } finally { f.close(); }
            }
        } catch (Exception e) {
            throw mapErr("rename", e, from);
        }
    }

    @Override
    public File localFile(String path) {
        return null;
    }
}
