package com.teledrive.android.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minimal SMB 2.1 server for TeleDrive. Implements the subset Windows / smbj / jcifs clients need:
 * NEGOTIATE, NTLMv2 SESSION_SETUP, TREE_CONNECT (shares Local / Mounts / mount names),
 * CREATE, READ, WRITE, CLOSE, FLUSH, QUERY_DIRECTORY, QUERY_INFO, SET_INFO (rename/delete/truncate), LOGOFF.
 * Signing and encryption are not enabled (dialect 2.1).
 */
public class SmbServerCore {

    public interface Log { void log(String msg); }

    public static class SessionInfo {
        public String protocol = "SMB";
        public String user;
        public String ip;
        public long since;
    }

    // SMB2 commands
    private static final int CMD_NEGOTIATE = 0x0000, CMD_SESSION_SETUP = 0x0001, CMD_LOGOFF = 0x0002,
            CMD_TREE_CONNECT = 0x0003, CMD_TREE_DISCONNECT = 0x0004, CMD_CREATE = 0x0005, CMD_CLOSE = 0x0006,
            CMD_FLUSH = 0x0007, CMD_READ = 0x0008, CMD_WRITE = 0x0009, CMD_LOCK = 0x000A, CMD_IOCTL = 0x000B,
            CMD_CANCEL = 0x000C, CMD_ECHO = 0x000D, CMD_QUERY_DIRECTORY = 0x000E, CMD_CHANGE_NOTIFY = 0x000F,
            CMD_QUERY_INFO = 0x0010, CMD_SET_INFO = 0x0011, CMD_OPLOCK_BREAK = 0x0012;

    // NT status codes
    private static final int STATUS_SUCCESS = 0x00000000;
    private static final int STATUS_NO_MORE_FILES = 0x80000006;
    private static final int STATUS_MORE_PROCESSING_REQUIRED = 0xC0000016;
    private static final int STATUS_END_OF_FILE = 0xC0000008;
    private static final int STATUS_INVALID_PARAMETER = 0xC000000D;
    private static final int STATUS_INVALID_DEVICE_REQUEST = 0xC0000010;
    private static final int STATUS_ACCESS_DENIED = 0xC0000022;
    private static final int STATUS_BUFFER_TOO_SMALL = 0xC0000023;
    private static final int STATUS_OBJECT_NAME_INVALID = 0xC0000033;
    private static final int STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034;
    private static final int STATUS_OBJECT_NAME_COLLISION = 0xC0000035;
    private static final int STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003A;
    private static final int STATUS_SHARING_VIOLATION = 0xC0000043;
    private static final int STATUS_FILE_CLOSED = 0xC0000128;
    private static final int STATUS_LOGON_FAILURE = 0xC000006D;
    private static final int STATUS_FILE_IS_A_DIRECTORY = 0xC00000BA;
    private static final int STATUS_NOT_SUPPORTED = 0xC00000BB;
    private static final int STATUS_BAD_NETWORK_NAME = 0xC00000CC;
    private static final int STATUS_NETWORK_NAME_DELETED = 0xC00000C9;
    private static final int STATUS_NOT_A_DIRECTORY = 0xC0000103;
    private static final int STATUS_USER_SESSION_DELETED = 0xC0000203;

    private static final int FLAG_SERVER_TO_REDIR = 0x00000001;
    private static final int FLAG_RELATED = 0x00000004;

    private final int port;
    private final String bindHost;
    private final VfsRouter router;
    private final UserStore users;
    private final File tempDir;
    private final Log log;
    private final long startTime = System.currentTimeMillis();
    private final byte[] serverGuid = new byte[16];

    private volatile boolean running;
    private volatile ServerSocket server;
    private final java.util.Set<Conn> conns = ConcurrentHashMap.newKeySet();
    private final Map<Conn, SessionInfo> sessions = new ConcurrentHashMap<>();

    public SmbServerCore(int port, String bindHost, VfsRouter router, UserStore users, File tempDir, Log log) {
        this.port = port;
        this.bindHost = bindHost;
        this.router = router;
        this.users = users;
        this.tempDir = tempDir;
        this.log = log;
        new SecureRandom().nextBytes(serverGuid);
    }

    public int start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(bindHost, port), 16);
        running = true;
        Thread t = new Thread(this::acceptLoop, "smb-accept");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        for (Conn c : conns) c.close();
        conns.clear();
        sessions.clear();
    }

    public int port() { return server != null ? server.getLocalPort() : port; }

    public List<SessionInfo> sessions() {
        List<SessionInfo> out = new ArrayList<>(sessions.values());
        return out;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                Conn c = new Conn(s);
                conns.add(c);
                Thread t = new Thread(c, "smb-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    // ---------- connection ----------

    private class Conn implements Runnable {
        final Socket sock;
        final DataInputStream in;
        final DataOutputStream out;
        final String ip;
        volatile boolean closed;
        long lastSessionId; int lastTreeId;
        long nextSessionId = 0x1000, nextFileId = 1; int nextTreeId = 1;
        final Map<Long, SmbSession> smbSessions = new HashMap<>();
        final Map<Integer, SmbTree> trees = new HashMap<>();
        final Map<Long, SmbHandle> handles = new HashMap<>();
        SessionInfo info;

        Conn(Socket s) throws IOException {
            sock = s;
            ip = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
            in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
            out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
        }

        public void run() {
            try {
                while (!closed) {
                    byte[] hdr = new byte[4];
                    readFully(hdr);
                    int b0 = hdr[0] & 0xff;
                    int len = ((hdr[1] & 0xff) << 16) | ((hdr[2] & 0xff) << 8) | (hdr[3] & 0xff);
                    if (b0 == 0x85) {
                        out.write(new byte[]{(byte) 0x83, 0, 0, 0});
                        out.flush();
                        continue;
                    }
                    if (b0 != 0x00) {
                        if (len > 0 && len < (8 << 20)) readFully(new byte[len]);
                        continue;
                    }
                    if (len == 0) continue; // keepalive
                    if (len > (16 << 20)) break;
                    byte[] pkt = new byte[len];
                    readFully(pkt);
                    processPacket(pkt);
                }
            } catch (Exception ignored) {
            } finally {
                close();
                conns.remove(this);
            }
        }

        void readFully(byte[] b) throws IOException {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
        }

        void close() {
            closed = true;
            try { sock.close(); } catch (Exception ignored) { }
            for (SmbHandle h : handles.values()) {
                try { if (h.raf != null) h.raf.close(); } catch (Exception ignored) { }
                try { if (h.stream != null) h.stream.close(); } catch (Exception ignored) { }
                if (h.tempFile != null) { try { h.tempFile.delete(); } catch (Exception ignored) { } }
            }
            handles.clear();
            trees.clear();
            smbSessions.clear();
            sessions.remove(this);
        }

        void processPacket(byte[] pkt) throws IOException {
            List<byte[]> responses = new ArrayList<>();
            ByteBuffer bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN);
            int off = 0;
            while (off + 64 <= pkt.length) {
                int command = bb.getShort(off + 0x0C) & 0xffff;
                int creditReq = bb.getShort(off + 0x0E) & 0xffff;
                int flags = bb.getInt(off + 0x10);
                int nextCommand = bb.getInt(off + 0x14);
                long messageId = bb.getLong(off + 0x18);
                int treeId = bb.getInt(off + 0x24);
                long sessionId = bb.getLong(off + 0x28);
                int end = nextCommand > 0 ? off + nextCommand : pkt.length;
                if (end > pkt.length || end < off + 64) break;
                byte[] body = Arrays.copyOfRange(pkt, off + 64, end);
                if ((flags & FLAG_RELATED) != 0) {
                    if (sessionId == 0) sessionId = lastSessionId;
                    if (treeId == 0) treeId = lastTreeId;
                }
                SmbRequest req = new SmbRequest(command, creditReq, messageId, sessionId, treeId, body);
                SmbResponse resp = new SmbResponse();
                resp.command = command;
                resp.messageId = messageId;
                resp.sessionId = sessionId;
                resp.treeId = treeId;
                try {
                    dispatch(req, resp);
                } catch (Throwable t) {
                    error(resp, STATUS_INVALID_PARAMETER);
                }
                if (resp.sessionId != 0) lastSessionId = resp.sessionId;
                if (resp.treeId != 0) lastTreeId = resp.treeId;
                byte[] full = new byte[64 + resp.body.length];
                putHeader(full, resp.status, command, Math.max(creditReq, 1), resp.messageId, resp.sessionId, resp.treeId, resp.body.length);
                System.arraycopy(resp.body, 0, full, 64, resp.body.length);
                responses.add(full);
                if (nextCommand <= 0) break;
                off += nextCommand;
            }
            if (responses.isEmpty()) return;
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            for (int i = 0; i < responses.size(); i++) {
                byte[] r = responses.get(i);
                if (i < responses.size() - 1) {
                    int padded = (r.length + 7) & ~7;
                    w32(r, 0x14, padded);
                    payload.write(r, 0, r.length);
                    for (int p = r.length; p < padded; p++) payload.write(0);
                } else {
                    payload.write(r, 0, r.length);
                }
            }
            byte[] body = payload.toByteArray();
            byte[] frame = new byte[4 + body.length];
            frame[0] = 0;
            frame[1] = (byte) (body.length >> 16);
            frame[2] = (byte) (body.length >> 8);
            frame[3] = (byte) body.length;
            System.arraycopy(body, 0, frame, 4, body.length);
            synchronized (out) {
                out.write(frame);
                out.flush();
            }
        }

        void putHeader(byte[] h, int status, int command, int credits, long messageId, long sessionId, int treeId, int bodyLen) {
            h[0] = (byte) 0xFE; h[1] = 'S'; h[2] = 'M'; h[3] = 'B';
            w16(h, 0x04, 64);
            w16(h, 0x06, 1); // CreditCharge
            w32(h, 0x08, status);
            w16(h, 0x0C, command);
            w16(h, 0x0E, credits);
            w32(h, 0x10, FLAG_SERVER_TO_REDIR);
            w32(h, 0x14, 0);
            w64(h, 0x18, messageId);
            w32(h, 0x24, treeId);
            w64(h, 0x28, sessionId);
        }

        void error(SmbResponse resp, int status) {
            resp.status = status;
            resp.body = new byte[]{9, 0, 0, 0, 0, 0, 0, 0};
        }

        // ---------- dispatch ----------

        void dispatch(SmbRequest req, SmbResponse resp) throws IOException {
            switch (req.command) {
                case CMD_NEGOTIATE: handleNegotiate(req, resp); return;
                case CMD_SESSION_SETUP: handleSessionSetup(req, resp); return;
                case CMD_LOGOFF: handleLogoff(req, resp); return;
                case CMD_TREE_CONNECT: handleTreeConnect(req, resp); return;
                case CMD_TREE_DISCONNECT: handleTreeDisconnect(req, resp); return;
                case CMD_CREATE: handleCreate(req, resp); return;
                case CMD_CLOSE: handleClose(req, resp); return;
                case CMD_FLUSH: handleFlush(req, resp); return;
                case CMD_READ: handleRead(req, resp); return;
                case CMD_WRITE: handleWrite(req, resp); return;
                case CMD_QUERY_DIRECTORY: handleQueryDirectory(req, resp); return;
                case CMD_QUERY_INFO: handleQueryInfo(req, resp); return;
                case CMD_SET_INFO: handleSetInfo(req, resp); return;
                case CMD_ECHO: resp.status = STATUS_SUCCESS; resp.body = new byte[]{4, 0, 0, 0}; return;
                case CMD_CANCEL: resp.status = STATUS_SUCCESS; resp.body = new byte[0]; return;
                case CMD_IOCTL: error(resp, STATUS_NOT_SUPPORTED); return;
                case CMD_LOCK: case CMD_CHANGE_NOTIFY:
                default: error(resp, STATUS_NOT_SUPPORTED);
            }
        }

        void handleNegotiate(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int dialectCount = u16(b, 2);
            int chosen = 0;
            for (int i = 0; i < dialectCount && 36 + i * 2 + 2 <= b.length; i++) {
                int d = u16(b, 36 + i * 2);
                if (d == 0x0210) { chosen = 0x0210; break; }
                if (d == 0x0202 && chosen == 0) chosen = 0x0202;
            }
            if (chosen == 0) chosen = 0x0210;
            byte[] spnego = Ntlm.mechList();
            Out o = new Out();
            o.u16(65);
            o.u16(0); // security mode: signing disabled
            o.u16(chosen);
            o.u16(0); // negotiate context count
            o.bytes(serverGuid);
            o.u32(0); // capabilities
            o.u32(1 << 20); // max transact
            o.u32(1 << 20); // max read
            o.u32(1 << 20); // max write
            o.u64(filetime(System.currentTimeMillis()));
            o.u64(filetime(startTime));
            o.u16(64 + 64); // security buffer offset (after 64-byte header + 64-byte fixed body)
            o.u16(spnego.length);
            o.u32(0); // negotiate context offset
            o.bytes(spnego);
            resp.status = STATUS_SUCCESS;
            resp.body = o.toByteArray();
        }

        void handleSessionSetup(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int flags = b[2] & 0xff;
            int secOff = u16(b, 12) - 64;
            int secLen = u16(b, 14);
            byte[] token = secOff >= 0 && secOff + secLen <= b.length ? Arrays.copyOfRange(b, secOff, secOff + secLen) : new byte[0];
            boolean spnego = !(token.length > 0 && token[0] == 'N' && Ntlm.indexOf(token, Ntlm.MAGIC) == 0);
            SmbSession ss = smbSessions.get(req.sessionId);
            if (ss == null) {
                ss = new SmbSession();
                ss.id = ++nextSessionId;
                ss.challenge = new byte[8];
                new SecureRandom().nextBytes(ss.challenge);
                smbSessions.put(ss.id, ss);
                resp.sessionId = ss.id;
            }
            int type = Ntlm.typeOf(token);
            if (type == 1) {
                byte[] type2 = Ntlm.makeChallenge(ss.challenge, filetime(System.currentTimeMillis()));
                byte[] tokenOut = spnego ? Ntlm.negTokenResp(1, type2) : type2;
                Out o = new Out();
                o.u16(9);
                o.u16(0); // session flags
                o.u16(64 + 8);
                o.u16(tokenOut.length);
                o.bytes(tokenOut);
                resp.status = STATUS_MORE_PROCESSING_REQUIRED;
                resp.body = o.toByteArray();
                resp.sessionId = ss.id;
                return;
            }
            if (type == 3) {
                Ntlm.Type3 t3 = Ntlm.parseType3(token);
                ShareUser u = t3 != null ? users.find(t3.username) : null;
                boolean ok = u != null && Passwords.verifyNtlmV2(u.ntHash, t3.username, t3.domain, ss.challenge, t3.ntResponse);
                if (!ok) {
                    log.log("[smb " + ip + "] login failed: user=" + (t3 != null ? "'" + t3.username + "'" : "?")
                            + " found=" + (u != null) + " ntRespLen=" + (t3 != null ? t3.ntResponse.length : -1));
                    error(resp, STATUS_LOGON_FAILURE);
                    resp.sessionId = ss.id;
                    return;
                }
                ss.authenticated = true;
                ss.user = u;
                ss.vfs = router.forUser(u);
                byte[] tokenOut = spnego ? Ntlm.negTokenResp(0, null) : new byte[0];
                Out o = new Out();
                o.u16(9);
                o.u16(0); // session flags: no signing
                o.u16(64 + 8);
                o.u16(tokenOut.length);
                o.bytes(tokenOut);
                resp.status = STATUS_SUCCESS;
                resp.body = o.toByteArray();
                resp.sessionId = ss.id;
                SessionInfo si = new SessionInfo();
                si.user = u.username;
                si.ip = ip;
                si.since = System.currentTimeMillis();
                this.info = si;
                sessions.put(this, si);
                log.log("[smb " + ip + "] login: " + u.username);
                return;
            }
            error(resp, STATUS_LOGON_FAILURE);
            resp.sessionId = ss.id;
        }

        void handleLogoff(SmbRequest req, SmbResponse resp) {
            SmbSession ss = smbSessions.remove(req.sessionId);
            smbSessions.values().removeIf(s -> !s.authenticated);
            if (smbSessions.isEmpty() || (ss != null && ss.authenticated)) {
                sessions.remove(this);
                this.info = null;
            }
            resp.status = STATUS_SUCCESS;
            resp.body = new byte[]{4, 0, 0, 0};
        }

        void handleTreeConnect(SmbRequest req, SmbResponse resp) {
            SmbSession ss = smbSessions.get(req.sessionId);
            if (ss == null || !ss.authenticated) { error(resp, STATUS_USER_SESSION_DELETED); return; }
            byte[] b = req.body;
            int po = u16(b, 4) - 64, pl = u16(b, 6);
            String path = po >= 0 && po + pl <= b.length ? new String(b, po, pl, StandardCharsets.UTF_16LE) : "";
            String share = path;
            int i = share.lastIndexOf('\\');
            if (i >= 0) share = share.substring(i + 1);
            String base;
            if (share.equalsIgnoreCase("Local")) base = "/Local";
            else if (share.equalsIgnoreCase("Mounts")) base = "/Mounts";
            else if (share.equalsIgnoreCase("TeleDrive")) base = "/";
            else {
                // allow connecting straight to a Telegram account folder or a mount by its name
                String foundRoot = null;
                try {
                    for (Vfs.Entry e : router.list("/")) {
                        if (e.name.equalsIgnoreCase(share) && !e.name.equalsIgnoreCase("Local") && !e.name.equalsIgnoreCase("Mounts")) {
                            foundRoot = e.name;
                            break;
                        }
                    }
                } catch (Exception ignored) { }
                if (foundRoot != null) {
                    base = "/" + foundRoot;
                } else {
                    String found = null;
                    try {
                        for (Vfs.Entry e : router.list("/Mounts")) if (e.name.equalsIgnoreCase(share)) { found = e.name; break; }
                    } catch (Exception ignored) { }
                    if (found == null) { error(resp, STATUS_BAD_NETWORK_NAME); return; }
                    base = "/Mounts/" + found;
                }
            }
            if (!ss.vfs.canReadPath(base)) { error(resp, STATUS_ACCESS_DENIED); return; }
            SmbTree tree = new SmbTree();
            tree.id = nextTreeId++;
            tree.share = share;
            tree.base = base;
            tree.vfs = ss.vfs;
            tree.readOnly = ss.vfs.isReadOnly();
            trees.put(tree.id, tree);
            resp.treeId = tree.id;
            Out o = new Out();
            o.u16(16);
            o.u8(0x01); // DISK
            o.u8(0);
            o.u32(0); // share flags
            o.u32(0); // capabilities
            o.u32(tree.readOnly ? 0x00120089 : 0x001F01FF);
            resp.status = STATUS_SUCCESS;
            resp.body = o.toByteArray();
        }

        void handleTreeDisconnect(SmbRequest req, SmbResponse resp) {
            trees.remove(req.treeId);
            resp.status = STATUS_SUCCESS;
            resp.body = new byte[]{4, 0, 0, 0};
        }

        void handleCreate(SmbRequest req, SmbResponse resp) {
            ActivityGate.folderUsed();
            SmbTree tree = trees.get(req.treeId);
            if (tree == null) { error(resp, STATUS_NETWORK_NAME_DELETED); return; }
            try {
                byte[] b = req.body;
                int desired = i32(b, 24);
                int disposition = i32(b, 36);
                int options = i32(b, 40);
                int nameOff = u16(b, 44) - 64;
                int nameLen = u16(b, 46);
                String rel = nameLen > 0 && nameOff >= 0 && nameOff + nameLen <= b.length
                        ? new String(b, nameOff, nameLen, StandardCharsets.UTF_16LE) : "";
                String vpath = joinSmb(tree.base, rel);
                boolean wantDir = (options & 0x00000001) != 0 || vpath.equals(tree.base);
                boolean deleteOnClose = (options & 0x00001000) != 0;
                boolean wantsWrite = (desired & (0x00000002 | 0x00000004 | 0x00000100 | 0x00010000 | 0x10000000 | 0x40000000)) != 0;
                boolean overwriteDisp = disposition == 0 || disposition == 4 || disposition == 5;
                if ((wantsWrite || overwriteDisp || disposition == 2) && tree.readOnly) { error(resp, STATUS_ACCESS_DENIED); return; }
                Vfs.Entry st = null;
                try { st = tree.vfs.stat(vpath); }
                catch (Vfs.NotFound nf) { }
                catch (Vfs.Denied d) { error(resp, STATUS_ACCESS_DENIED); return; }
                SmbHandle h = new SmbHandle();
                h.id = nextFileId++;
                h.tree = tree;
                h.path = vpath;
                h.deleteOnClose = deleteOnClose;
                int action;
                if (wantDir) {
                    if (st != null && !st.dir) { error(resp, STATUS_NOT_A_DIRECTORY); return; }
                    if (st == null) {
                        if (disposition == 2 || disposition == 3 || disposition == 5) {
                            if (tree.readOnly) { error(resp, STATUS_ACCESS_DENIED); return; }
                            tree.vfs.mkdir(vpath);
                            h.dir = true;
                            h.mtime = System.currentTimeMillis();
                            action = 2;
                        } else { error(resp, STATUS_OBJECT_NAME_NOT_FOUND); return; }
                    } else {
                        if (disposition == 2) { error(resp, STATUS_OBJECT_NAME_COLLISION); return; }
                        h.dir = true;
                        h.mtime = st.mtime;
                        action = 1;
                    }
                } else {
                    if (st != null && st.dir) { error(resp, STATUS_FILE_IS_A_DIRECTORY); return; }
                    boolean exists = st != null;
                    if (exists && disposition == 2) { error(resp, STATUS_OBJECT_NAME_COLLISION); return; }
                    if (!exists && disposition == 1) { error(resp, STATUS_OBJECT_NAME_NOT_FOUND); return; }
                    File tmp = File.createTempFile("smb-", ".tmp", tempDir);
                    h.tempFile = tmp;
                    boolean write = wantsWrite || overwriteDisp || !exists;
                    if (write && tree.readOnly) { tmp.delete(); error(resp, STATUS_ACCESS_DENIED); return; }
                    h.write = write;
                    h.existedBefore = exists;
                    if (exists) {
                        h.size = st.size;
                        h.mtime = st.mtime;
                        if (write) {
                            if (overwriteDisp) {
                                h.size = 0;
                                h.mtime = System.currentTimeMillis();
                                h.dirty = true;
                                action = (disposition == 0) ? 0 : 3;
                            } else {
                                try (InputStream is = tree.vfs.openRead(vpath, 0); OutputStream os = new FileOutputStream(tmp)) {
                                    LocalVfs.copy(is, os);
                                }
                                action = 1;
                            }
                            h.raf = new RandomAccessFile(tmp, "rw");
                        } else {
                            File local = tree.vfs.localFile(vpath);
                            if (local != null) h.raf = new RandomAccessFile(local, "r");
                            else h.stream = tree.vfs.openRead(vpath, 0);
                            tmp.delete();
                            h.tempFile = null;
                            action = 1;
                        }
                    } else {
                        h.size = 0;
                        h.mtime = System.currentTimeMillis();
                        h.dirty = true;
                        h.raf = new RandomAccessFile(tmp, "rw");
                        action = 2;
                    }
                }
                handles.put(h.id, h);
                byte[] out = new byte[88];
                w16(out, 0, 89);
                w32(out, 4, action);
                long ft = filetime(h.mtime);
                w64(out, 8, ft);
                w64(out, 16, ft);
                w64(out, 24, ft);
                w64(out, 32, ft);
                long alloc = ((h.size + 4095) / 4096) * 4096;
                w64(out, 40, alloc);
                w64(out, 48, h.size);
                w32(out, 56, h.dir ? 0x10 : 0x20);
                w64(out, 64, h.id);
                w64(out, 72, h.id);
                resp.status = STATUS_SUCCESS;
                resp.body = out;
            } catch (Vfs.Denied d) {
                error(resp, STATUS_ACCESS_DENIED);
            } catch (Vfs.NotFound nf) {
                error(resp, STATUS_OBJECT_NAME_NOT_FOUND);
            } catch (Exception e) {
                error(resp, STATUS_OBJECT_NAME_NOT_FOUND);
            }
        }

        void handleClose(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            long id = u64(b, 8);
            SmbHandle h = handles.remove(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            long size = h.size;
            long mtime = h.mtime;
            boolean dir = h.dir;
            try (ActivityGate.Lease ignored = ActivityGate.beginRead()) {
                commitHandle(h);
            } catch (Exception ignored) { }
            byte[] out = new byte[60];
            w16(out, 0, 60);
            long ft = filetime(mtime);
            w64(out, 8, ft);
            w64(out, 16, ft);
            w64(out, 24, ft);
            w64(out, 32, ft);
            w64(out, 40, ((size + 4095) / 4096) * 4096);
            w64(out, 48, size);
            w32(out, 56, dir ? 0x10 : 0x20);
            resp.status = STATUS_SUCCESS;
            resp.body = out;
        }

        void commitHandle(SmbHandle h) {
            if (h.raf != null) { try { h.raf.close(); } catch (Exception ignored) { } h.raf = null; }
            if (h.stream != null) { try { h.stream.close(); } catch (Exception ignored) { } h.stream = null; }
            if (h.write && h.tree != null) {
                if (h.deleteOnClose) {
                    try { h.tree.vfs.delete(h.path); } catch (Exception ignored) { }
                } else if (h.dirty && h.tempFile != null && h.tempFile.exists()) {
                    try { h.tree.vfs.put(h.path, h.tempFile); } catch (Exception e) { log.log("[smb] could not save " + h.path + ": " + e.getMessage()); }
                }
            } else if (h.deleteOnClose && h.tree != null) {
                try { h.tree.vfs.delete(h.path); } catch (Exception ignored) { }
            }
            if (h.tempFile != null) {
                try { h.tempFile.delete(); } catch (Exception ignored) { }
                h.tempFile = null;
            }
        }

        void handleFlush(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            long id = u64(b, 8);
            SmbHandle h = handles.get(id);
            if (h != null && h.raf != null) { try { h.raf.getFD().sync(); } catch (Exception ignored) { } }
            resp.status = STATUS_SUCCESS;
            resp.body = new byte[]{4, 0, 0, 0};
        }

        void handleRead(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int length = i32(b, 4);
            long offset = u64(b, 8);
            long id = u64(b, 16);
            SmbHandle h = handles.get(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            if (h.dir) { error(resp, STATUS_INVALID_DEVICE_REQUEST); return; }
            if (length < 0) length = 0;
            if (length > (1 << 20)) length = 1 << 20;
            try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                byte[] data;
                if (h.raf != null) {
                    long flen = h.raf.length();
                    if (offset >= flen) { error(resp, STATUS_END_OF_FILE); return; }
                    int toRead = (int) Math.min(length, flen - offset);
                    data = new byte[toRead];
                    h.raf.seek(offset);
                    int got = 0;
                    while (got < toRead) {
                        int n = h.raf.read(data, got, toRead - got);
                        if (n < 0) break;
                        got += n;
                    }
                    lease.touch();
                    if (got < toRead) data = Arrays.copyOf(data, got);
                } else {
                    if (h.stream == null || offset != h.streamPos) {
                        if (h.stream != null) { try { h.stream.close(); } catch (Exception ignored) { } }
                        h.stream = h.tree.vfs.openRead(h.path, offset);
                        h.streamPos = offset;
                    }
                    data = new byte[length];
                    int got = 0;
                    while (got < length) {
                        int n = h.stream.read(data, got, length - got);
                        if (n < 0) break;
                        got += n;
                    }
                    lease.touch();
                    h.streamPos += got;
                    if (got == 0) { error(resp, STATUS_END_OF_FILE); return; }
                    if (got < length) data = Arrays.copyOf(data, got);
                }
                if (data.length == 0) { error(resp, STATUS_END_OF_FILE); return; }
                resp.status = STATUS_SUCCESS;
                resp.body = readResp(data);
            } catch (Vfs.Denied d) {
                error(resp, STATUS_ACCESS_DENIED);
            } catch (Exception e) {
                error(resp, STATUS_INVALID_PARAMETER);
            }
        }

        byte[] readResp(byte[] data) {
            byte[] out = new byte[16 + data.length];
            w16(out, 0, 17);
            out[2] = (byte) (64 + 16);
            w32(out, 4, data.length);
            System.arraycopy(data, 0, out, 16, data.length);
            return out;
        }

        void handleWrite(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int dataOff = u16(b, 2) - 64;
            int length = i32(b, 4);
            long offset = u64(b, 8);
            long id = u64(b, 16);
            SmbHandle h = handles.get(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            if (h.dir || !h.write || h.raf == null) { error(resp, STATUS_ACCESS_DENIED); return; }
            if (dataOff < 0 || length < 0 || dataOff + length > b.length) { error(resp, STATUS_INVALID_PARAMETER); return; }
            try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                h.raf.seek(offset);
                h.raf.write(b, dataOff, length);
                lease.touch();
                long end = offset + length;
                if (end > h.size) h.size = end;
                h.dirty = true;
                byte[] out = new byte[16];
                w16(out, 0, 17);
                w32(out, 4, length);
                resp.status = STATUS_SUCCESS;
                resp.body = out;
            } catch (Exception e) {
                error(resp, STATUS_ACCESS_DENIED);
            }
        }

        void handleQueryDirectory(SmbRequest req, SmbResponse resp) {
            ActivityGate.folderUsed();
            byte[] b = req.body;
            int infoClass = b[2] & 0xff;
            int flags = b[3] & 0xff;
            int fileIndex = i32(b, 4);
            long id = u64(b, 8);
            int outLen = i32(b, 28);
            SmbHandle h = handles.get(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            if (!h.dir) { error(resp, STATUS_INVALID_PARAMETER); return; }
            try {
                if (h.dirEntries == null || (flags & 0x01) != 0 || (flags & 0x10) != 0) {
                    loadDirEntries(h);
                    h.dirIndex = 0;
                }
                if ((flags & 0x04) != 0) {
                    if (h.dirEntries == null) loadDirEntries(h);
                    h.dirIndex = Math.max(0, fileIndex);
                }
                if (h.dirEntries == null) { error(resp, STATUS_INVALID_PARAMETER); return; }
                int total = h.dirEntries.size();
                if (h.dirIndex >= total) {
                    error(resp, STATUS_NO_MORE_FILES);
                    return;
                }
                int limit = Math.max(0, Math.min(outLen, 1 << 20));
                List<byte[]> recs = new ArrayList<>();
                int bytes = 0;
                int count = 0;
                while (h.dirIndex + count < total) {
                    int idx = (int) (h.dirIndex + count);
                    Vfs.Entry e = h.dirEntries.get(idx);
                    byte[] rec = dirRecord(infoClass, e, idx, 1000 + idx);
                    int padded = (rec.length + 7) & ~7;
                    if (count > 0 && bytes + rec.length > limit) break;
                    recs.add(rec);
                    bytes += padded;
                    count++;
                    if (bytes >= limit) break;
                }
                if (count == 0) {
                    error(resp, STATUS_NO_MORE_FILES);
                    return;
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                for (int i = 0; i < recs.size(); i++) {
                    byte[] rec = recs.get(i);
                    int padded = (rec.length + 7) & ~7;
                    if (i < recs.size() - 1) {
                        w32(rec, 0, padded);
                        buf.write(rec, 0, rec.length);
                        for (int p = rec.length; p < padded; p++) buf.write(0);
                    } else {
                        w32(rec, 0, 0);
                        buf.write(rec, 0, rec.length);
                    }
                }
                h.dirIndex += count;
                resp.status = STATUS_SUCCESS;
                resp.body = queryDirResp(buf.toByteArray());
            } catch (Vfs.Denied d) {
                error(resp, STATUS_ACCESS_DENIED);
            } catch (Exception e) {
                error(resp, STATUS_INVALID_PARAMETER);
            }
        }

        void loadDirEntries(SmbHandle h) throws IOException {
            List<Vfs.Entry> list = h.tree.vfs.list(h.path);
            Collections.sort(list, new Comparator<Vfs.Entry>() {
                public int compare(Vfs.Entry a, Vfs.Entry b) {
                    if (a.dir != b.dir) return a.dir ? -1 : 1;
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
            List<Vfs.Entry> all = new ArrayList<>();
            Vfs.Entry st = null;
            try { st = h.tree.vfs.stat(h.path); } catch (IOException ignored) { }
            long t = st != null ? st.mtime : System.currentTimeMillis();
            all.add(new Vfs.Entry(".", true, 0, t));
            all.add(new Vfs.Entry("..", true, 0, t));
            for (Vfs.Entry e : list) if (!e.name.equals(".") && !e.name.equals("..")) all.add(e);
            h.dirEntries = all;
        }

        byte[] queryDirResp(byte[] buffer) {
            byte[] out = new byte[8 + buffer.length];
            w16(out, 0, 9);
            w16(out, 2, 64 + 8);
            w32(out, 4, buffer.length);
            System.arraycopy(buffer, 0, out, 8, buffer.length);
            return out;
        }

        byte[] dirRecord(int infoClass, Vfs.Entry e, int index, long fileId) {
            byte[] name = e.name.getBytes(StandardCharsets.UTF_16LE);
            int fixed;
            switch (infoClass) {
                case 0x01: fixed = 64; break;
                case 0x02: fixed = 68; break;
                case 0x03: fixed = 94; break;
                case 0x0C: fixed = 12; break;
                case 0x25: fixed = 104; break;
                case 0x26: fixed = 80; break;
                default: fixed = 64; infoClass = 0x01;
            }
            byte[] rec = new byte[fixed + name.length];
            w32(rec, 4, index);
            if (infoClass == 0x0C) {
                w32(rec, 8, name.length);
                System.arraycopy(name, 0, rec, 12, name.length);
                return rec;
            }
            long ft = filetime(e.mtime);
            w64(rec, 8, ft);
            w64(rec, 16, ft);
            w64(rec, 24, ft);
            w64(rec, 32, ft);
            w64(rec, 40, e.size);
            w64(rec, 48, ((e.size + 4095) / 4096) * 4096);
            w32(rec, 56, e.dir ? 0x10 : 0x20);
            w32(rec, 60, name.length);
            if (infoClass == 0x02 || infoClass == 0x03 || infoClass == 0x25 || infoClass == 0x26) w32(rec, 64, 0);
            if (infoClass == 0x25) w64(rec, 96, fileId);
            if (infoClass == 0x26) w64(rec, 72, fileId);
            System.arraycopy(name, 0, rec, fixed, name.length);
            return rec;
        }

        void handleQueryInfo(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int infoType = b[2] & 0xff;
            int infoClass = b[3] & 0xff;
            int outLen = i32(b, 4);
            long id = u64(b, 24);
            SmbHandle h = handles.get(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            try {
                byte[] data;
                if (infoType == 1) {
                    data = fileInfo(h, infoClass);
                } else if (infoType == 2) {
                    data = fsInfo(infoClass);
                } else {
                    error(resp, STATUS_NOT_SUPPORTED);
                    return;
                }
                if (data == null) { error(resp, STATUS_NOT_SUPPORTED); return; }
                if (data.length > outLen && outLen > 0) data = Arrays.copyOf(data, outLen);
                byte[] out = new byte[8 + data.length];
                w16(out, 0, 9);
                w16(out, 2, 64 + 8);
                w32(out, 4, data.length);
                System.arraycopy(data, 0, out, 8, data.length);
                resp.status = STATUS_SUCCESS;
                resp.body = out;
            } catch (Exception e) {
                error(resp, STATUS_INVALID_PARAMETER);
            }
        }

        byte[] fileInfo(SmbHandle h, int infoClass) {
            long ft = filetime(h.mtime);
            long alloc = ((h.size + 4095) / 4096) * 4096;
            int attrs = h.dir ? 0x10 : 0x20;
            String relName = relName(h.tree, h.path);
            switch (infoClass) {
                case 0x04: { // FileBasicInformation
                    Out o = new Out();
                    o.u64(ft); o.u64(ft); o.u64(ft); o.u64(ft);
                    o.u32(attrs); o.u32(0);
                    return o.toByteArray();
                }
                case 0x05: { // FileStandardInformation
                    Out o = new Out();
                    o.u64(alloc); o.u64(h.size); o.u32(1);
                    o.u8(h.deleteOnClose ? 1 : 0); o.u8(h.dir ? 1 : 0); o.u16(0);
                    return o.toByteArray();
                }
                case 0x06: { // FileInternalInformation
                    Out o = new Out();
                    o.u64(h.id);
                    return o.toByteArray();
                }
                case 0x07: { Out o = new Out(); o.u32(0); return o.toByteArray(); }
                case 0x08: { Out o = new Out(); o.u32(h.tree.readOnly ? 0x00120089 : 0x001F01FF); return o.toByteArray(); }
                case 0x09: { // FileNameInformation
                    byte[] nb = relName.getBytes(StandardCharsets.UTF_16LE);
                    Out o = new Out();
                    o.u32(nb.length); o.bytes(nb);
                    return o.toByteArray();
                }
                case 0x0E: { Out o = new Out(); o.u64(0); return o.toByteArray(); }
                case 0x10: case 0x11: { Out o = new Out(); o.u32(0); return o.toByteArray(); }
                case 0x12: { // FileAllInformation
                    byte[] nb = relName.getBytes(StandardCharsets.UTF_16LE);
                    Out o = new Out();
                    // Basic
                    o.u64(ft); o.u64(ft); o.u64(ft); o.u64(ft); o.u32(attrs); o.u32(0);
                    // Standard
                    o.u64(alloc); o.u64(h.size); o.u32(1); o.u8(h.deleteOnClose ? 1 : 0); o.u8(h.dir ? 1 : 0); o.u16(0);
                    // Internal
                    o.u64(h.id);
                    // Ea
                    o.u32(0);
                    // Access
                    o.u32(h.tree.readOnly ? 0x00120089 : 0x001F01FF);
                    // Position
                    o.u64(0);
                    // Mode
                    o.u32(0);
                    // Alignment
                    o.u32(0);
                    // Name
                    o.u32(nb.length); o.bytes(nb);
                    return o.toByteArray();
                }
                case 0x22: { // FileNetworkOpenInformation
                    Out o = new Out();
                    o.u64(ft); o.u64(ft); o.u64(ft); o.u64(ft);
                    o.u64(alloc); o.u64(h.size); o.u32(attrs); o.u32(0);
                    return o.toByteArray();
                }
                case 0x23: { Out o = new Out(); o.u32(attrs); o.u32(0); return o.toByteArray(); }
                default: return null;
            }
        }

        byte[] fsInfo(int infoClass) {
            switch (infoClass) {
                case 0x01: { // FileFsVolumeInformation
                    byte[] label = "TeleDrive".getBytes(StandardCharsets.UTF_16LE);
                    Out o = new Out();
                    o.u64(filetime(startTime));
                    o.u32(0x54444C56);
                    o.u32(label.length);
                    o.u8(0);
                    o.bytes(label);
                    return o.toByteArray();
                }
                case 0x03: { // FileFsSizeInformation
                    Out o = new Out();
                    long total = 2048L * 1024 * 1024; // 8 TB in 4K units
                    o.u64(total); o.u64(total / 2); o.u32(8); o.u32(512);
                    return o.toByteArray();
                }
                case 0x04: { Out o = new Out(); o.u32(7); o.u32(0x20); return o.toByteArray(); }
                case 0x05: { // FileFsAttributeInformation
                    byte[] name = "NTFS".getBytes(StandardCharsets.UTF_16LE);
                    Out o = new Out();
                    o.u32(0x0000000F); o.u32(255); o.u32(name.length); o.bytes(name);
                    return o.toByteArray();
                }
                case 0x07: { // FileFsFullSizeInformation
                    Out o = new Out();
                    long total = 2048L * 1024 * 1024;
                    o.u64(total); o.u64(total / 2); o.u32(8); o.u32(512); o.u64(total / 2 * 4096);
                    return o.toByteArray();
                }
                case 0x08: return null;
                default: return null;
            }
        }

        void handleSetInfo(SmbRequest req, SmbResponse resp) {
            byte[] b = req.body;
            int infoType = b[2] & 0xff;
            int infoClass = b[3] & 0xff;
            int length = i32(b, 4);
            int bufOff = u16(b, 8) - 64;
            long id = u64(b, 16);
            SmbHandle h = handles.get(id);
            if (h == null) { error(resp, STATUS_FILE_CLOSED); return; }
            if (bufOff < 0 || length < 0 || bufOff + length > b.length) { error(resp, STATUS_INVALID_PARAMETER); return; }
            byte[] buf = Arrays.copyOfRange(b, bufOff, bufOff + length);
            try {
                if (infoType != 1) { error(resp, STATUS_NOT_SUPPORTED); return; }
                switch (infoClass) {
                    case 0x04: // FileBasicInformation: attributes/times accepted and ignored
                        resp.status = STATUS_SUCCESS;
                        resp.body = new byte[]{2, 0};
                        return;
                    case 0x0A: { // FileRenameInformation
                        if (h.tree.readOnly) { error(resp, STATUS_ACCESS_DENIED); return; }
                        int nameLen = i32(buf, 16);
                        if (nameLen < 0 || 20 + nameLen > buf.length) { error(resp, STATUS_INVALID_PARAMETER); return; }
                        String newRel = new String(buf, 20, nameLen, StandardCharsets.UTF_16LE);
                        String newPath = joinSmb(h.tree.base, newRel);
                        if (h.write && h.raf != null && h.dirty) {
                            // flush current data before the rename so the new path gets the content
                            try { h.raf.getFD().sync(); } catch (Exception ignored) { }
                        }
                        h.tree.vfs.rename(h.path, newPath);
                        h.path = newPath;
                        resp.status = STATUS_SUCCESS;
                        resp.body = new byte[]{2, 0};
                        return;
                    }
                    case 0x0D: { // FileDispositionInformation (delete on close)
                        if (h.tree.readOnly) { error(resp, STATUS_ACCESS_DENIED); return; }
                        boolean del = buf.length > 0 && buf[0] != 0;
                        h.deleteOnClose = del;
                        resp.status = STATUS_SUCCESS;
                        resp.body = new byte[]{2, 0};
                        return;
                    }
                    case 0x13: // FileAllocationInformation
                    case 0x14: { // FileEndOfFileInformation
                        if (!h.write || h.raf == null) { error(resp, STATUS_ACCESS_DENIED); return; }
                        long eof = u64(buf, 0);
                        if (eof < 0) { error(resp, STATUS_INVALID_PARAMETER); return; }
                        h.raf.setLength(eof);
                        h.size = eof;
                        h.dirty = true;
                        resp.status = STATUS_SUCCESS;
                        resp.body = new byte[]{2, 0};
                        return;
                    }
                    case 0x0E: { // FilePositionInformation
                        resp.status = STATUS_SUCCESS;
                        resp.body = new byte[]{2, 0};
                        return;
                    }
                    default:
                        error(resp, STATUS_NOT_SUPPORTED);
                        return;
                }
            } catch (Vfs.Denied d) {
                error(resp, STATUS_ACCESS_DENIED);
            } catch (Exception e) {
                error(resp, STATUS_ACCESS_DENIED);
            }
        }
    }

    // ---------- helpers ----------

    private static String joinSmb(String base, String rel) throws Vfs.Denied {
        String s = rel == null ? "" : rel.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        StringBuilder b = new StringBuilder(base.equals("/") ? "" : base);
        if (!s.isEmpty()) {
            for (String seg : s.split("/")) {
                if (seg.isEmpty() || seg.equals(".")) continue;
                if (seg.equals("..")) throw new Vfs.Denied("Invalid path");
                b.append('/').append(seg);
            }
        }
        return Vfs.norm(b.length() == 0 ? "/" : b.toString());
    }

    private static String relName(SmbTree tree, String path) {
        String p = Vfs.norm(path);
        String base = Vfs.norm(tree.base);
        String rel = p;
        if (base.equals("/")) {
            rel = p;
        } else if (p.equalsIgnoreCase(base)) {
            rel = "/";
        } else if (p.toLowerCase(Locale.US).startsWith(base.toLowerCase(Locale.US) + "/")) {
            rel = p.substring(base.length());
        }
        if (rel.equals("/") || rel.isEmpty()) return "\\";
        return "\\" + rel.substring(1).replace('/', '\\');
    }

    private static long filetime(long ms) {
        if (ms <= 0) ms = System.currentTimeMillis();
        return (ms + 11644473600000L) * 10000L;
    }

    private static int u16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    private static int i32(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24); }
    private static long u64(byte[] b, int o) { return (i32(b, o) & 0xffffffffL) | ((long) i32(b, o + 4) << 32); }
    private static void w16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
    private static void w32(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24); }
    private static void w64(byte[] b, int o, long v) { w32(b, o, (int) v); w32(b, o + 4, (int) (v >>> 32)); }

    private static class Out {
        final ByteArrayOutputStream bs = new ByteArrayOutputStream();
        void u8(int v) { bs.write(v & 0xff); }
        void u16(int v) { bs.write(v & 0xff); bs.write((v >> 8) & 0xff); }
        void u32(int v) { u16(v & 0xffff); u16((v >>> 16) & 0xffff); }
        void u64(long v) { u32((int) v); u32((int) (v >>> 32)); }
        void bytes(byte[] b) { bs.write(b, 0, b.length); }
        byte[] toByteArray() { return bs.toByteArray(); }
    }

    private static class SmbRequest {
        final int command, creditReq, treeId;
        final long messageId, sessionId;
        final byte[] body;
        SmbRequest(int command, int creditReq, long messageId, long sessionId, int treeId, byte[] body) {
            this.command = command; this.creditReq = creditReq; this.messageId = messageId; this.sessionId = sessionId; this.treeId = treeId; this.body = body;
        }
    }

    private static class SmbResponse {
        int status = STATUS_SUCCESS;
        int command;
        long messageId, sessionId;
        int treeId;
        byte[] body = new byte[0];
    }

    private static class SmbSession {
        long id;
        byte[] challenge;
        boolean authenticated;
        ShareUser user;
        ScopedVfs vfs;
    }

    private static class SmbTree {
        int id;
        String share;
        String base;
        ScopedVfs vfs;
        boolean readOnly;
    }

    private static class SmbHandle {
        long id;
        SmbTree tree;
        String path;
        boolean dir;
        boolean write;
        boolean dirty;
        boolean deleteOnClose;
        boolean existedBefore;
        RandomAccessFile raf;
        InputStream stream;
        long streamPos;
        File tempFile;
        long size;
        long mtime;
        long dirIndex;
        List<Vfs.Entry> dirEntries;
    }
}
