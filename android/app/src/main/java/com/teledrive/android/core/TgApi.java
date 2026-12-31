package com.teledrive.android.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Telegram drive API on top of {@link MtProto} using the account auth key saved by the QR login.
 * Finds the storage channel (created by TeleDrive on the desktop), loads its drive index
 * ({@code teledisco-indice.json}) and downloads file parts with upload.getFile.
 */
public class TgApi {

    public interface Log {
        void log(String msg);
    }

    /** The cached file_reference of a document expired; the message must be fetched again. */
    public static class FileRefExpired extends IOException {
        public FileRefExpired(String msg) { super(msg); }
    }

    /** The saved Telegram session is no longer valid (unlinked/revoked). */
    public static class SessionExpired extends IOException {
        public SessionExpired(String msg) { super(msg); }
    }

    /** Location of a downloadable file part (document or photo size). */
    public static class Loc {
        public boolean photo;
        public long id;
        public long accessHash;
        public byte[] fileRef;
        public int dcId;
        public String thumb = "";
        public long size;
    }

    public static class Channel {
        public long id;
        public long accessHash;
        public String title = "";
    }

    // API constructors (layer 198)
    private static final int MESSAGES_GET_DIALOGS = 0xa0f4cb4f;
    private static final int MESSAGES_GET_HISTORY = 0x4423e6c5;
    private static final int MESSAGES_SEARCH = 0x29ee847a;
    private static final int MESSAGES_GET_MESSAGES = 0x63c66506;
    private static final int CHANNELS_GET_MESSAGES = 0xad8c9a23;
    private static final int CHANNELS_GET_FULL_CHANNEL = 0x08736a09;
    private static final int UPLOAD_GET_FILE = 0xbe5335be;
    private static final int UPLOAD_SAVE_FILE_PART = 0xb304a621;
    private static final int UPLOAD_SAVE_BIG_FILE_PART = 0xde7b673d;
    private static final int MESSAGES_SEND_MEDIA = 0x7852834e;
    private static final int INPUT_MEDIA_UPLOADED_DOCUMENT = 0x037c9330;
    private static final int INPUT_FILE = 0xf52ff27f;
    private static final int INPUT_FILE_BIG = 0xfa4f0bb5;
    private static final int DOCUMENT_ATTRIBUTE_FILENAME = 0x15590068;
    private static final int CHANNELS_DELETE_MESSAGES = 0x84c1fd4e;
    private static final int MESSAGES_DELETE_MESSAGES = 0xe58e95d2;
    private static final int MESSAGES_UPDATE_PINNED_MESSAGE = 0xd2aaf7ec;
    private static final int HELP_GET_CONFIG = 0xc4f9186b;
    private static final int AUTH_EXPORT_AUTHORIZATION = 0xe5bfffcd;
    private static final int AUTH_IMPORT_AUTHORIZATION = 0xa57a7dad;
    private static final int PART_SIZE = 512 * 1024;
    private static final long BIG_FILE_THRESHOLD = 10L * 1024 * 1024;

    private static final int INPUT_PEER_EMPTY = 0x7f3b18ea;
    private static final int INPUT_PEER_CHAT = 0x35a95cb9;
    private static final int INPUT_PEER_CHANNEL = 0x27bcbbfc;
    private static final int INPUT_PEER_USER = 0xdde8a54c;
    private static final int INPUT_CHANNEL = 0xf35aec28;
    private static final int INPUT_MESSAGE_ID = 0xa676a322;
    private static final int INPUT_DOCUMENT_FILE_LOCATION = 0xbad07584;
    private static final int INPUT_PHOTO_FILE_LOCATION = 0x40181ffe;
    private static final int INPUT_MESSAGES_FILTER_EMPTY = 0x57e2f66c;

    public static final String CHANNEL_TITLE = "Tele2Drive";
    public static final String CHANNEL_MARK = "#teledisco-v1";
    public static final String INDEX_FILE_NAME = "teledisco-indice.json";
    public static final int CHUNK = 512 * 1024;

    private final int apiId;
    private final String apiHash;
    private final long userId;
    private final int homeDc;
    private final String host;
    private final int port;
    private final byte[] authKey;
    private final Log log;

    private MtProto conn;
    private final Map<Integer, MtProto> dcConns = new HashMap<>();
    private final Map<Integer, String> dcAddr = new HashMap<>();
    private Channel channel;

    public TgApi(int apiId, String apiHash, long userId, int dcId, String host, int port, byte[] authKey, Log log) {
        this.apiId = apiId;
        this.apiHash = apiHash == null ? "" : apiHash;
        this.userId = userId;
        this.homeDc = dcId <= 0 ? 4 : dcId;
        this.host = host == null ? "" : host;
        this.port = port <= 0 ? 443 : port;
        this.authKey = authKey;
        this.log = log == null ? s -> { } : log;
    }

    public int homeDc() { return homeDc; }
    public long userId() { return userId; }

    public synchronized void close() {
        if (conn != null) { try { conn.close(); } catch (Exception ignored) { } conn = null; }
        for (MtProto c : dcConns.values()) { try { c.close(); } catch (Exception ignored) { } }
        dcConns.clear();
    }

    private static String defaultAddr(int dc) {
        switch (dc) {
            case 1: return "149.154.175.59:443";
            case 2: return "149.154.167.41:443";
            case 3: return "149.154.175.100:443";
            case 4: return "149.154.167.91:443";
            case 5: return "91.108.56.119:443";
            default: return null;
        }
    }

    private MtProto newConn() {
        MtProto c = new MtProto(msg -> log.log(msg));
        c.setClientInfo(apiId, "TeleDrive", "Android", "0.1.0", "en", "en");
        return c;
    }

    private void ensureHome() throws IOException {
        if (conn != null) return;
        List<String> addrs = new ArrayList<>();
        if (!host.isEmpty()) addrs.add(host + ":" + port);
        String def = defaultAddr(homeDc);
        if (def != null && !addrs.contains(def)) addrs.add(def);
        IOException last = null;
        for (String a : addrs) {
            String ip = a;
            int p = 443;
            int colon = a.lastIndexOf(':');
            if (colon > 0) {
                ip = a.substring(0, colon);
                try { p = Integer.parseInt(a.substring(colon + 1)); } catch (Exception ignored) { p = 443; }
            }
            try {
                MtProto c = newConn();
                c.connectTcp(ip, p, 12000);
                c.setExistingAuthKey(authKey);
                conn = c;
                return;
            } catch (IOException e) {
                last = e;
                log.log("Telegram: connect " + a + " failed: " + e.getMessage());
            }
        }
        throw last != null ? last : new IOException("Cannot connect to Telegram");
    }

    private TlSchema.TlObj callHome(byte[] req) throws IOException {
        for (int attempt = 0; ; attempt++) {
            ensureHome();
            try {
                return TlSchema.decode(conn.call(req));
            } catch (MtProto.RpcError e) {
                log.log("Telegram: request 0x" + Integer.toHexString(Tl.getInt(req, 0)) + " failed: " + e.code + " " + e.text);
                checkAuth(e);
                throw e;
            } catch (IOException e) {
                if (attempt >= 1) throw e;
                log.log("Telegram: connection error (" + e.getMessage() + "), reconnecting");
                try { conn.close(); } catch (Exception ignored) { }
                conn = null;
            }
        }
    }

    private static void checkAuth(MtProto.RpcError e) throws SessionExpired {
        String t = e.text == null ? "" : e.text;
        if (t.startsWith("AUTH_KEY_UNREGISTERED") || t.startsWith("AUTH_KEY_INVALID")
                || t.startsWith("SESSION_REVOKED") || t.startsWith("SESSION_EXPIRED")
                || t.startsWith("USER_DEACTIVATED") || t.startsWith("AUTH_KEY_DUPLICATED")) {
            throw new SessionExpired("Telegram session expired — link the account again (" + t + ")");
        }
    }

    // ---------- storage channel discovery ----------

    public synchronized Channel findStorageChannel() throws IOException {
        if (channel != null) return channel;
        int offsetDate = 0, offsetId = 0, peerKind = 0;
        long peerId = 0, peerHash = 0;
        Channel fallback = null;
        List<Channel> candidates = new ArrayList<>();
        for (int page = 0; page < 10; page++) {
            TlSchema.TlObj res = callHome(dialogsRequest(offsetDate, offsetId, peerKind, peerId, peerHash, 100));
            List<Object> chats = res.list("chats");
            StringBuilder titles = new StringBuilder();
            if (chats != null) {
                for (Object o : chats) {
                    if (!(o instanceof TlSchema.TlObj)) continue;
                    TlSchema.TlObj ch = (TlSchema.TlObj) o;
                    if (!"channel".equals(ch.ctor)) continue;
                    String title = ch.str("title");
                    long flags = ch.num("flags", 0);
                    boolean creator = (flags & 1) != 0;
                    if (titles.length() < 400) titles.append(title).append(creator ? "* " : " ");
                    if (title != null && title.equalsIgnoreCase(CHANNEL_TITLE)) {
                        Channel c = new Channel();
                        c.id = ch.num("id", 0);
                        c.accessHash = ch.num("access_hash", 0);
                        c.title = title;
                        if (creator && aboutHasMarker(c)) {
                            channel = c;
                            return c;
                        }
                        if (fallback == null) fallback = c;
                    } else if (creator) {
                        Channel c = new Channel();
                        c.id = ch.num("id", 0);
                        c.accessHash = ch.num("access_hash", 0);
                        c.title = title == null ? "" : title;
                        candidates.add(c);
                    }
                }
            }
            List<Object> dialogs = res.list("dialogs");
            log.log("Telegram: dialogs page " + page + ": dialogs=" + (dialogs == null ? 0 : dialogs.size())
                    + " chats=" + (chats == null ? 0 : chats.size()) + " owned channels: " + titles);
            // No exact title match: look for the drive marker in the channels the user owns.
            for (Channel c : candidates) {
                if (aboutHasMarker(c)) {
                    log.log("Telegram: found drive channel by marker: " + c.title);
                    channel = c;
                    return c;
                }
            }
            candidates.clear();
            if (fallback != null) {
                channel = fallback;
                return fallback;
            }
            if (dialogs == null || dialogs.isEmpty()) break;
            Object lastObj = dialogs.get(dialogs.size() - 1);
            if (!(lastObj instanceof TlSchema.TlObj)) break;
            TlSchema.TlObj last = (TlSchema.TlObj) lastObj;
            offsetId = (int) last.num("top_message", 0);
            TlSchema.TlObj peer = last.obj("peer");
            if (peer == null) break;
            long[] ip = toInputPeer(peer, res);
            if (ip == null) break;
            peerKind = (int) ip[0];
            peerId = ip[1];
            peerHash = ip[2];
            offsetDate = messageDate(res, offsetId);
            log.log("Telegram: next dialogs page offset: peerKind=" + peerKind + " peerId=" + peerId
                    + " offsetId=" + offsetId + " offsetDate=" + offsetDate);
        }
        return null;
    }

    private byte[] dialogsRequest(int offsetDate, int offsetId, int peerKind, long peerId, long peerHash, int limit) {
        Tl.W w = new Tl.W().i32(MESSAGES_GET_DIALOGS).i32(0);
        w.i32(offsetDate).i32(offsetId);
        if (peerKind == 1) w.i32(INPUT_PEER_CHANNEL).i64(peerId).i64(peerHash);
        else if (peerKind == 2) w.i32(INPUT_PEER_CHAT).i64(peerId);
        else if (peerKind == 3) w.i32(INPUT_PEER_USER).i64(peerId).i64(peerHash);
        else w.i32(INPUT_PEER_EMPTY);
        w.i32(limit).i64(0);
        return w.toByteArray();
    }

    private long[] toInputPeer(TlSchema.TlObj peer, TlSchema.TlObj res) {
        if ("peerChannel".equals(peer.ctor)) {
            long id = peer.num("channel_id", 0);
            long h = findAccessHash(res.list("chats"), id);
            return h == Long.MIN_VALUE ? null : new long[]{1, id, h};
        }
        if ("peerChat".equals(peer.ctor)) {
            return new long[]{2, peer.num("chat_id", 0), 0};
        }
        if ("peerUser".equals(peer.ctor)) {
            long id = peer.num("user_id", 0);
            long h = findAccessHash(res.list("users"), id);
            return h == Long.MIN_VALUE ? null : new long[]{3, id, h};
        }
        return null;
    }

    private static long findAccessHash(List<Object> objs, long id) {
        if (objs == null) return Long.MIN_VALUE;
        for (Object o : objs) {
            if (!(o instanceof TlSchema.TlObj)) continue;
            TlSchema.TlObj t = (TlSchema.TlObj) o;
            if (t.num("id", Long.MIN_VALUE) == id && t.has("access_hash")) return t.num("access_hash", 0);
        }
        return Long.MIN_VALUE;
    }

    private static int messageDate(TlSchema.TlObj res, int topMsgId) {
        List<Object> msgs = res.list("messages");
        if (msgs != null) {
            for (Object o : msgs) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj m = (TlSchema.TlObj) o;
                if (m.num("id", -1) == topMsgId) return (int) m.num("date", 0);
            }
        }
        return 0;
    }

    private boolean aboutHasMarker(Channel c) {
        try {
            Tl.W w = new Tl.W().i32(CHANNELS_GET_FULL_CHANNEL).i32(INPUT_CHANNEL).i64(c.id).i64(c.accessHash);
            TlSchema.TlObj res = callHome(w.toByteArray());
            TlSchema.TlObj full = res.obj("full_chat");
            if (full != null) {
                String about = full.str("about");
                return about != null && about.contains(CHANNEL_MARK);
            }
        } catch (Exception e) {
            log.log("Telegram: getFullChannel failed: " + e.getMessage());
        }
        return false;
    }

    // ---------- drive index ----------

    public synchronized byte[] downloadLatestIndex() throws IOException {
        Channel ch = findStorageChannel();
        if (ch == null) throw new IOException("Telegram storage channel not found (open TeleDrive on a PC once to create it)");
        TlSchema.TlObj res = getHistory(ch, 30);
        TlSchema.TlObj best = findIndexMessage(res);
        if (best == null) {
            TlSchema.TlObj r2 = searchIndex(ch);
            if (r2 != null) best = findIndexMessage(r2);
        }
        if (best == null) throw new IOException("No drive index (" + INDEX_FILE_NAME + ") found in the Telegram channel");
        TlSchema.TlObj doc = docOf(best);
        Loc loc = docLoc(doc);
        return downloadAll(loc);
    }

    private TlSchema.TlObj getHistory(Channel ch, int limit) throws IOException {
        Tl.W w = new Tl.W().i32(MESSAGES_GET_HISTORY).i32(INPUT_PEER_CHANNEL).i64(ch.id).i64(ch.accessHash)
                .i32(0).i32(0).i32(0).i32(limit).i32(0).i32(0).i64(0);
        return callHome(w.toByteArray());
    }

    private TlSchema.TlObj searchIndex(Channel ch) {
        try {
            Tl.W w = new Tl.W().i32(MESSAGES_SEARCH).i32(0).i32(INPUT_PEER_CHANNEL).i64(ch.id).i64(ch.accessHash)
                    .str(INDEX_FILE_NAME).i32(INPUT_MESSAGES_FILTER_EMPTY)
                    .i32(0).i32(0).i32(0).i32(0).i32(10).i32(0).i32(0).i64(0);
            return callHome(w.toByteArray());
        } catch (Exception e) {
            log.log("Telegram: index search failed: " + e.getMessage());
            return null;
        }
    }

    private TlSchema.TlObj findIndexMessage(TlSchema.TlObj res) {
        if (res == null) return null;
        List<Object> msgs = res.list("messages");
        if (msgs == null) return null;
        TlSchema.TlObj best = null;
        long bestId = -1;
        long bestRev = -1;
        for (Object o : msgs) {
            if (!(o instanceof TlSchema.TlObj)) continue;
            TlSchema.TlObj m = (TlSchema.TlObj) o;
            if (!"message".equals(m.ctor)) continue;
            TlSchema.TlObj doc = docOf(m);
            if (doc == null) continue;
            if (!INDEX_FILE_NAME.equals(filenameOf(doc))) continue;
            long id = m.num("id", 0);
            // The caption carries "#teledisco-v1 index rev N". An older snapshot uploaded by a
            // device with an outdated index has a bigger message id but a lower revision.
            long rev = indexRevOf(m);
            if (rev > bestRev || (rev == bestRev && id > bestId)) {
                bestRev = rev;
                bestId = id;
                best = m;
            }
        }
        return best;
    }

    private static long indexRevOf(TlSchema.TlObj m) {
        try {
            String txt = m.str("message");
            if (txt == null) txt = m.str("text");
            if (txt == null) return -1;
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("index rev (\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(txt);
            return mt.find() ? Long.parseLong(mt.group(1)) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static TlSchema.TlObj docOf(TlSchema.TlObj m) {
        TlSchema.TlObj media = m.obj("media");
        if (media == null) return null;
        if ("messageMediaDocument".equals(media.ctor)) {
            TlSchema.TlObj doc = media.obj("document");
            if (doc == null) {
                List<Object> alt = media.list("alt_documents");
                if (alt != null && !alt.isEmpty() && alt.get(0) instanceof TlSchema.TlObj) doc = (TlSchema.TlObj) alt.get(0);
            }
            return doc;
        }
        return null;
    }

    private static String filenameOf(TlSchema.TlObj doc) {
        List<Object> attrs = doc.list("attributes");
        if (attrs == null) return null;
        for (Object a : attrs) {
            if (!(a instanceof TlSchema.TlObj)) continue;
            TlSchema.TlObj at = (TlSchema.TlObj) a;
            if ("documentAttributeFilename".equals(at.ctor)) return at.str("file_name");
        }
        return null;
    }

    private static Loc docLoc(TlSchema.TlObj doc) {
        Loc l = new Loc();
        l.photo = false;
        l.id = doc.num("id", 0);
        l.accessHash = doc.num("access_hash", 0);
        l.fileRef = doc.bytes("file_reference");
        l.dcId = (int) doc.num("dc_id", 0);
        l.size = doc.num("size", 0);
        return l;
    }

    private byte[] downloadAll(Loc loc) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long off = 0;
        while (off < 256L * 1024 * 1024) {
            // upload.getFile requires the limit (and offset) to be divisible by 4096; ask for a
            // full aligned chunk and let the server truncate at the end of the document.
            byte[] chunk = getFileBytes(loc, off, CHUNK);
            if (chunk == null || chunk.length == 0) break;
            out.write(chunk);
            off += chunk.length;
            if (loc.size > 0 && off >= loc.size) break;
            if (loc.size <= 0 && chunk.length < CHUNK) break;
        }
        return out.toByteArray();
    }

    // ---------- message resolution ----------

    /** Resolves the document/photo location for a message id in a channel (or a plain chat). */
    public synchronized Loc resolvePart(String chatType, long chatId, long chatHash, int msgId, String thumb) throws IOException {
        TlSchema.TlObj res;
        if ("channel".equalsIgnoreCase(chatType)) {
            Tl.W w = new Tl.W().i32(CHANNELS_GET_MESSAGES).i32(INPUT_CHANNEL).i64(chatId).i64(chatHash)
                    .i32(Tl.VECTOR).i32(1).i32(INPUT_MESSAGE_ID).i32(msgId);
            res = callHome(w.toByteArray());
        } else {
            Tl.W w = new Tl.W().i32(MESSAGES_GET_MESSAGES).i32(Tl.VECTOR).i32(1).i32(INPUT_MESSAGE_ID).i32(msgId);
            res = callHome(w.toByteArray());
        }
        return locFromMessages(res, msgId, thumb);
    }

    private Loc locFromMessages(TlSchema.TlObj res, int msgId, String thumb) throws IOException {
        List<Object> msgs = res.list("messages");
        TlSchema.TlObj msg = null;
        if (msgs != null) {
            for (Object o : msgs) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj m = (TlSchema.TlObj) o;
                if ("message".equals(m.ctor) && m.num("id", -1) == msgId) {
                    msg = m;
                    break;
                }
            }
        }
        if (msg == null) throw new Vfs.NotFound("Telegram message " + msgId);
        TlSchema.TlObj media = msg.obj("media");
        if (media == null) throw new Vfs.NotFound("Telegram message " + msgId + " has no file");
        if ("messageMediaDocument".equals(media.ctor)) {
            TlSchema.TlObj doc = docOf(msg);
            if (doc == null) throw new Vfs.NotFound("Telegram message " + msgId + " has no document");
            return docLoc(doc);
        }
        if ("messageMediaPhoto".equals(media.ctor)) {
            TlSchema.TlObj ph = media.obj("photo");
            if (ph == null) throw new Vfs.NotFound("Telegram message " + msgId + " has no photo");
            Loc l = new Loc();
            l.photo = true;
            l.id = ph.num("id", 0);
            l.accessHash = ph.num("access_hash", 0);
            l.fileRef = ph.bytes("file_reference");
            l.dcId = (int) ph.num("dc_id", 0);
            l.thumb = thumb != null && !thumb.isEmpty() ? thumb : bestPhotoThumb(ph);
            return l;
        }
        throw new Vfs.NotFound("Telegram message " + msgId + " has unsupported media " + media.ctor);
    }

    private String bestPhotoThumb(TlSchema.TlObj ph) {
        List<Object> sizes = ph.list("sizes");
        String best = "y";
        int bestSize = -1;
        if (sizes != null) {
            for (Object o : sizes) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj sz = (TlSchema.TlObj) o;
                String type = sz.str("type");
                int size = (int) sz.num("size", 0);
                if (type == null || type.isEmpty()) continue;
                if (size > bestSize) {
                    bestSize = size;
                    best = type;
                }
            }
        }
        return best;
    }

    // ---------- file download ----------

    public synchronized byte[] getFileBytes(Loc loc, long offset, int limit) throws IOException {
        int dc = loc.dcId <= 0 ? homeDc : loc.dcId;
        for (int attempt = 0; attempt < 4; attempt++) {
            Tl.W w = new Tl.W().i32(UPLOAD_GET_FILE).i32(0);
            if (loc.photo) {
                w.i32(INPUT_PHOTO_FILE_LOCATION).i64(loc.id).i64(loc.accessHash)
                        .bytes(loc.fileRef).str(loc.thumb == null ? "" : loc.thumb);
            } else {
                w.i32(INPUT_DOCUMENT_FILE_LOCATION).i64(loc.id).i64(loc.accessHash)
                        .bytes(loc.fileRef).str("");
            }
            w.i64(offset).i32(limit);
            try {
                MtProto c = connForDc(dc);
                TlSchema.TlObj res = TlSchema.decode(c.call(w.toByteArray()));
                if ("upload.file".equals(res.ctor)) {
                    byte[] b = res.bytes("bytes");
                    return b == null ? new byte[0] : b;
                }
                throw new IOException("Unexpected Telegram upload response " + res.ctor);
            } catch (MtProto.RpcError e) {
                String t = e.text == null ? "" : e.text;
                if (t.startsWith("FILE_MIGRATE_")) {
                    try {
                        dc = Integer.parseInt(t.substring("FILE_MIGRATE_".length()));
                    } catch (Exception ex) {
                        throw e;
                    }
                    loc.dcId = dc;
                    continue;
                }
                if (t.startsWith("FILE_REFERENCE_")) throw new FileRefExpired(t);
                checkAuth(e);
                throw e;
            } catch (SessionExpired se) {
                throw se;
            } catch (IOException e) {
                if (dc == homeDc) {
                    try { if (conn != null) conn.close(); } catch (Exception ignored) { }
                    conn = null;
                } else {
                    MtProto x = dcConns.remove(dc);
                    if (x != null) try { x.close(); } catch (Exception ignored) { }
                }
                if (attempt >= 3) throw e;
                log.log("Telegram: download error (" + e.getMessage() + "), retrying");
            }
        }
        throw new IOException("Could not download from Telegram");
    }

    private MtProto connForDc(int dc) throws IOException {
        int d = dc <= 0 ? homeDc : dc;
        if (d == homeDc) {
            ensureHome();
            return conn;
        }
        MtProto c = dcConns.get(d);
        if (c != null) return c;
        ensureHome();
        TlSchema.TlObj exp = TlSchema.decode(conn.call(
                new Tl.W().i32(AUTH_EXPORT_AUTHORIZATION).i32(d).toByteArray()));
        long id = exp.num("id", 0);
        byte[] bytes = exp.bytes("bytes");
        String addr = dcAddress(d);
        if (addr == null) throw new IOException("Unknown Telegram data center " + d);
        String ip = addr;
        int p = 443;
        int colon = addr.lastIndexOf(':');
        if (colon > 0) {
            ip = addr.substring(0, colon);
            try { p = Integer.parseInt(addr.substring(colon + 1)); } catch (Exception ignored) { p = 443; }
        }
        log.log("Telegram: connecting to DC" + d + " for file download");
        MtProto nc = newConn();
        nc.connectTcp(ip, p, 12000);
        nc.generateAuthKey();
        TlSchema.decode(nc.call(new Tl.W().i32(AUTH_IMPORT_AUTHORIZATION).i64(id).bytes(bytes).toByteArray()));
        dcConns.put(d, nc);
        return nc;
    }

    private String dcAddress(int dc) throws IOException {
        String cached = dcAddr.get(dc);
        if (cached != null) return cached;
        ensureHome();
        TlSchema.TlObj cfg = TlSchema.decode(conn.call(new Tl.W().i32(HELP_GET_CONFIG).toByteArray()));
        List<Object> opts = cfg.list("dc_options");
        Map<Integer, String> found = new HashMap<>();
        if (opts != null) {
            for (Object o : opts) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj d = (TlSchema.TlObj) o;
                if (!"dcOption".equals(d.ctor)) continue;
                long fl = d.num("flags", 0);
                if ((fl & 1) != 0) continue;   // ipv6
                if ((fl & 2) != 0) continue;   // media_only
                if ((fl & 8) != 0) continue;   // cdn
                int id = (int) d.num("id", 0);
                String ip = d.str("ip_address");
                int p = (int) d.num("port", 443);
                if (id > 0 && ip != null) found.put(id, ip + ":" + p);
            }
        }
        dcAddr.putAll(found);
        return dcAddr.get(dc);
    }

    // ---------- upload / write operations ----------

    /** Uploads a file as a document message to the channel and returns its new message id. */
    public synchronized int uploadDocument(String name, String mime, File file, long chatId, long chatHash, String caption) throws IOException {
        return uploadDocumentRange(name, mime, file, 0, file.length(), chatId, chatHash, caption);
    }

    /** Uploads a byte range of a file as a document message (used for split multi-part uploads). */
    public synchronized int uploadDocumentRange(String name, String mime, File file, long offset, long length,
                                                long chatId, long chatHash, String caption) throws IOException {
        java.io.InputStream in = new java.io.FileInputStream(file);
        try {
            long skipped = 0;
            while (skipped < offset) {
                long s = in.skip(offset - skipped);
                if (s <= 0) {
                    if (in.read() < 0) throw new IOException("Cannot seek file to offset " + offset);
                    s = 1;
                }
                skipped += s;
            }
            return uploadStream(name, mime, in, length, chatId, chatHash, caption);
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
    }

    /** Uploads an in-memory buffer (drive index) as a document message; returns its message id. */
    public synchronized int uploadDocument(String name, String mime, byte[] data, long chatId, long chatHash, String caption) throws IOException {
        return uploadStream(name, mime, new java.io.ByteArrayInputStream(data), data.length, chatId, chatHash, caption);
    }

    private int uploadStream(String name, String mime, java.io.InputStream in, long size,
                             long chatId, long chatHash, String caption) throws IOException {
        if (size <= 0) throw new IOException("Empty files cannot be stored on Telegram");
        if (size > 2L * 1024 * 1024 * 1024) throw new IOException("Telegram does not accept files over 2 GB as one document");
        int parts = (int) ((size + PART_SIZE - 1) / PART_SIZE);
        boolean big = size > BIG_FILE_THRESHOLD;
        java.security.SecureRandom sr = new java.security.SecureRandom();
        long fileId = sr.nextLong() & Long.MAX_VALUE;
        if (fileId == 0) fileId = 1;
        java.security.MessageDigest md5;
        try { md5 = java.security.MessageDigest.getInstance("MD5"); } catch (Exception e) { throw new IOException(e); }
        byte[] buf = new byte[PART_SIZE];
        for (int i = 0; i < parts; i++) {
            UploadThrottle.waitWhileActive();
            int want = (int) Math.min(PART_SIZE, size - (long) i * PART_SIZE);
            int got = 0;
            while (got < want) {
                int r = in.read(buf, got, want - got);
                if (r < 0) throw new IOException("File changed while uploading");
                got += r;
            }
            md5.update(buf, 0, want);
            byte[] chunk = want == PART_SIZE ? buf : java.util.Arrays.copyOf(buf, want);
            Tl.W w = new Tl.W().i32(big ? UPLOAD_SAVE_BIG_FILE_PART : UPLOAD_SAVE_FILE_PART).i64(fileId).i32(i);
            if (big) w.i32(parts);
            w.bytes(chunk);
            TlSchema.TlObj res = callHome(w.toByteArray());
            if (!"boolTrue".equals(res.ctor)) {
                throw new IOException("Telegram refused file part " + i + " (" + res.ctor + ")");
            }
            UploadThrottle.pace(want);
        }
        UploadThrottle.waitWhileActive();
        String md5hex = hex(md5.digest());
        long randomId = sr.nextLong();
        Tl.W w = new Tl.W().i32(MESSAGES_SEND_MEDIA).i32(0) // flags
                .i32(INPUT_PEER_CHANNEL).i64(chatId).i64(chatHash)
                .i32(INPUT_MEDIA_UPLOADED_DOCUMENT).i32(0); // flags
        if (big) {
            w.i32(INPUT_FILE_BIG).i64(fileId).i32(parts).str(name);
        } else {
            w.i32(INPUT_FILE).i64(fileId).i32(parts).str(name).str(md5hex);
        }
        w.str(mime == null || mime.isEmpty() ? "application/octet-stream" : mime)
                .i32(Tl.VECTOR).i32(1).i32(DOCUMENT_ATTRIBUTE_FILENAME).str(name)
                .str(caption == null ? "" : caption)
                .i64(randomId);
        TlSchema.TlObj res = callHome(w.toByteArray());
        int msgId = sentMessageId(res, randomId);
        if (msgId <= 0) throw new IOException("Telegram did not return the new message id (" + res.ctor + ")");
        log.log("Telegram: uploaded " + name + " (" + size + " bytes) as message " + msgId);
        return msgId;
    }

    /** Progress of a resumable upload; called after each stored 512 KiB part. */
    public interface UploadProgress {
        void onProgress(long done, long total);
        boolean cancelled();
    }

    /** Thrown when the caller paused/cancelled a resumable upload. */
    public static class UploadCancelled extends IOException {
        public UploadCancelled(String msg) { super(msg); }
    }

    /**
     * Persistent state of a resumable upload: the Telegram file id, the next part to send and the
     * MD5 of the whole range. Callers persist it after every part so an interrupted upload can
     * continue from where it stopped (network drop, app restart, reboot).
     */
    public static class UploadHandle {
        public long fileId;
        public int nextPart;
        public int totalParts;
        public boolean big;
        public String md5;
    }

    /**
     * Uploads a file as a document message, resuming from {@code handle.nextPart} and keeping the
     * same {@code fileId} when the handle was saved by an earlier attempt. The drive index is NOT
     * updated here; the caller commits the returned message id to the drive index.
     */
    public int uploadDocumentResumable(String name, String mime, File file, long offset, long length,
                                       long chatId, long chatHash, String caption,
                                       UploadHandle h, UploadProgress cb) throws IOException {
        if (sizeCheck(length)) throw new IOException("Telegram does not accept files over 2 GB as one document");
        int parts = (int) ((length + PART_SIZE - 1) / PART_SIZE);
        boolean big = length > BIG_FILE_THRESHOLD;
        if (h.totalParts <= 0 || h.totalParts != parts || h.fileId == 0) {
            java.security.SecureRandom sr = new java.security.SecureRandom();
            long fileId = sr.nextLong() & Long.MAX_VALUE;
            if (fileId == 0) fileId = 1;
            h.fileId = fileId;
            h.nextPart = 0;
            h.totalParts = parts;
            h.big = big;
            h.md5 = null;
        }
        if (h.md5 == null) h.md5 = md5Range(file, offset, length);
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
        try {
            byte[] buf = new byte[PART_SIZE];
            int start = Math.max(0, Math.min(h.nextPart, parts));
            for (int i = start; i < parts; i++) {
                if (cb != null && cb.cancelled()) throw new UploadCancelled("Upload paused");
                int want = (int) Math.min(PART_SIZE, length - (long) i * PART_SIZE);
                raf.seek(offset + (long) i * PART_SIZE);
                raf.readFully(buf, 0, want);
                byte[] chunk = want == PART_SIZE ? buf : java.util.Arrays.copyOf(buf, want);
                Tl.W w = new Tl.W().i32(big ? UPLOAD_SAVE_BIG_FILE_PART : UPLOAD_SAVE_FILE_PART).i64(h.fileId).i32(i);
                if (big) w.i32(parts);
                w.bytes(chunk);
                TlSchema.TlObj res = callHome(w.toByteArray());
                if (!"boolTrue".equals(res.ctor)) {
                    throw new IOException("Telegram refused file part " + i + " (" + res.ctor + ")");
                }
                h.nextPart = i + 1;
                if (cb != null) cb.onProgress(Math.min(length, (long) (i + 1) * PART_SIZE), length);
                UploadThrottle.pace(want);
            }
        } finally {
            try { raf.close(); } catch (Exception ignored) { }
        }
        for (int attempt = 0; ; attempt++) {
            try {
                return sendUploadedMedia(name, mime, h, chatId, chatHash, caption);
            } catch (MtProto.RpcError e) {
                String t = e.text == null ? "" : e.text;
                boolean stale = t.contains("FILE_PART") || t.contains("FILE_ID_INVALID") || t.contains("FILE_REFERENCE")
                        || t.contains("FILE_PARTS_INVALID");
                if (stale && attempt == 0) {
                    log.log("Telegram: upload session expired (" + t + "), restarting from the first part");
                    h.fileId = 0;
                    h.nextPart = 0;
                    h.totalParts = 0;
                    h.md5 = null;
                    return uploadDocumentResumable(name, mime, file, offset, length, chatId, chatHash, caption, h, cb);
                }
                throw e;
            }
        }
    }

    private static boolean sizeCheck(long length) {
        return length <= 0 || length > 2L * 1024 * 1024 * 1024;
    }

    private static String md5Range(File file, long offset, long length) throws IOException {
        java.security.MessageDigest md5;
        try { md5 = java.security.MessageDigest.getInstance("MD5"); } catch (Exception e) { throw new IOException(e); }
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
        try {
            raf.seek(offset);
            byte[] buf = new byte[PART_SIZE];
            long left = length;
            while (left > 0) {
                int want = (int) Math.min(buf.length, left);
                raf.readFully(buf, 0, want);
                md5.update(buf, 0, want);
                left -= want;
            }
        } finally {
            try { raf.close(); } catch (Exception ignored) { }
        }
        return hex(md5.digest());
    }

    private int sendUploadedMedia(String name, String mime, UploadHandle h, long chatId, long chatHash, String caption) throws IOException {
        java.security.SecureRandom sr = new java.security.SecureRandom();
        long randomId = sr.nextLong();
        Tl.W w = new Tl.W().i32(MESSAGES_SEND_MEDIA).i32(0) // flags
                .i32(INPUT_PEER_CHANNEL).i64(chatId).i64(chatHash)
                .i32(INPUT_MEDIA_UPLOADED_DOCUMENT).i32(0); // flags
        if (h.big) {
            w.i32(INPUT_FILE_BIG).i64(h.fileId).i32(h.totalParts).str(name);
        } else {
            w.i32(INPUT_FILE).i64(h.fileId).i32(h.totalParts).str(name).str(h.md5);
        }
        w.str(mime == null || mime.isEmpty() ? "application/octet-stream" : mime)
                .i32(Tl.VECTOR).i32(1).i32(DOCUMENT_ATTRIBUTE_FILENAME).str(name)
                .str(caption == null ? "" : caption)
                .i64(randomId);
        TlSchema.TlObj res = callHome(w.toByteArray());
        int msgId = sentMessageId(res, randomId);
        if (msgId <= 0) throw new IOException("Telegram did not return the new message id (" + res.ctor + ")");
        log.log("Telegram: uploaded " + name + " as message " + msgId + " (" + h.totalParts + " part(s))");
        return msgId;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    private static int sentMessageId(TlSchema.TlObj res, long randomId) {
        if ("updateShortSentMessage".equals(res.ctor)) return (int) res.num("id", 0);
        List<Object> ups = res.list("updates");
        if (ups != null) {
            for (Object o : ups) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj u = (TlSchema.TlObj) o;
                if ("updateMessageID".equals(u.ctor) && u.num("random_id", 0) == randomId) {
                    return (int) u.num("id", 0);
                }
            }
            for (Object o : ups) {
                if (!(o instanceof TlSchema.TlObj)) continue;
                TlSchema.TlObj u = (TlSchema.TlObj) o;
                if ("updateNewChannelMessage".equals(u.ctor) || "updateNewMessage".equals(u.ctor)) {
                    TlSchema.TlObj m = u.obj("message");
                    if (m != null) return (int) m.num("id", 0);
                }
            }
        }
        return -1;
    }

    /** Pins a message in the channel (the drive index backup is pinned like on the desktop app). */
    public synchronized void pinMessage(long channelId, long channelHash, int msgId) throws IOException {
        Tl.W w = new Tl.W().i32(MESSAGES_UPDATE_PINNED_MESSAGE).i32(0)
                .i32(INPUT_PEER_CHANNEL).i64(channelId).i64(channelHash).i32(msgId);
        callHome(w.toByteArray());
    }

    /** Deletes messages from a channel or plain chat (best effort: callers may ignore failures). */
    public synchronized void deleteMessages(String chatType, long chatId, long chatHash, List<Integer> ids) throws IOException {
        if (ids == null || ids.isEmpty()) return;
        Tl.W w;
        if ("channel".equalsIgnoreCase(chatType)) {
            w = new Tl.W().i32(CHANNELS_DELETE_MESSAGES).i32(INPUT_CHANNEL).i64(chatId).i64(chatHash);
        } else {
            w = new Tl.W().i32(MESSAGES_DELETE_MESSAGES).i32(0);
        }
        w.i32(Tl.VECTOR).i32(ids.size());
        for (int id : ids) w.i32(id);
        callHome(w.toByteArray());
    }
}
