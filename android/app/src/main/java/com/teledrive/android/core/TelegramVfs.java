package com.teledrive.android.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Vfs over the TeleDrive Telegram storage: the folder tree comes from the drive index
 * ({@code teledisco-indice.json}) kept in the storage channel, and file bytes are downloaded from
 * the message documents with upload.getFile. Uploads, folders, renames and deletes update the
 * index and push a fresh (pinned) index backup into the channel, the same layout the desktop
 * TeleDrive app uses.
 */
public class TelegramVfs implements Vfs {

    public interface Log {
        void log(String msg);
    }

    private static final class Part {
        int msgId;
        long size;
        boolean hasChat;
        String chatType;
        long chatId;
        long chatHash;
        String thumb;
        boolean encrypted;
    }

    private static final class Node {
        String path;
        boolean dir;
        long size;
        long mtime;
        List<Part> parts;
    }

    private static final long INDEX_TTL_MS = 300_000L;

    private final TgApi api;
    private final Log log;

    private final Map<String, Node> byKey = new HashMap<>();
    private final Map<String, List<Node>> children = new HashMap<>();
    private volatile boolean loaded;
    private volatile long loadedAt;
    private final Object loadLock = new Object();
    private final Map<String, TgApi.Loc> locCache = new HashMap<>();
    /** Raw parsed drive index JSON (nodes + meta); mutations are written back to Telegram. */
    private Map<String, Object> indexDoc;

    public TelegramVfs(TgApi api, Log log) {
        this.api = api;
        this.log = log == null ? s -> { } : log;
    }

    public void close() {
        try { api.close(); } catch (Exception ignored) { }
    }

    /** Forces the index to be reloaded on next access (after account re-link or manual refresh). */
    public void invalidate() {
        synchronized (loadLock) {
            loaded = false;
            loadedAt = 0;
        }
        synchronized (locCache) {
            locCache.clear();
        }
    }

    private static String key(String path) {
        return Vfs.norm(path).toLowerCase(Locale.ROOT);
    }

    // ---------- index loading ----------

    private void ensureIndex() throws IOException {
        if (loaded && System.currentTimeMillis() - loadedAt < INDEX_TTL_MS) return;
        synchronized (loadLock) {
            if (loaded && System.currentTimeMillis() - loadedAt < INDEX_TTL_MS) return;
            try {
                byte[] json = api.downloadLatestIndex();
                buildTree(json);
                loaded = true;
                loadedAt = System.currentTimeMillis();
                log.log("Telegram: drive index loaded (" + byKey.size() + " entries)");
            } catch (TgApi.SessionExpired se) {
                throw se;
            } catch (IOException e) {
                if (loaded) {
                    loadedAt = System.currentTimeMillis();
                    log.log("Telegram: index refresh failed (" + e.getMessage() + "), using cached tree");
                } else {
                    throw e;
                }
            }
        }
    }

    private void buildTree(byte[] json) throws IOException {
        String text = new String(json, StandardCharsets.UTF_8);
        Map<String, Object> root = MiniJson.parseObject(text);
        if (root == null) throw new IOException("Telegram drive index is not valid JSON");
        applyDoc(root);
    }

    private void applyDoc(Map<String, Object> root) {
        this.indexDoc = root;
        List<Object> nodes = MiniJson.asList(root.get("nodes"));
        Map<String, Node> nk = new HashMap<>();
        Node rootNode = new Node();
        rootNode.path = "/";
        rootNode.dir = true;
        rootNode.mtime = System.currentTimeMillis();
        nk.put("/", rootNode);
        if (nodes != null) {
            for (Object o : nodes) {
                Map<String, Object> m = MiniJson.asObject(o);
                if (m == null) continue;
                String path = Vfs.norm(MiniJson.str(m, "path", "/"));
                if (path.equals("/")) continue;
                Node n = new Node();
                n.path = path;
                n.dir = "dir".equalsIgnoreCase(MiniJson.str(m, "type", "file"));
                n.size = MiniJson.num(m, "size", 0);
                n.mtime = MiniJson.num(m, "mtime", 0);
                if (!n.dir) {
                    n.parts = new ArrayList<>();
                    List<Object> parts = MiniJson.asList(m.get("parts"));
                    if (parts != null) {
                        for (Object po : parts) {
                            Map<String, Object> pm = MiniJson.asObject(po);
                            if (pm == null) continue;
                            Part p = new Part();
                            p.msgId = (int) MiniJson.num(pm, "msgId", 0);
                            p.size = MiniJson.num(pm, "size", 0);
                            Map<String, Object> chat = MiniJson.asObject(pm.get("chat"));
                            if (chat != null) {
                                p.hasChat = true;
                                p.chatType = MiniJson.str(chat, "type", "channel");
                                p.chatId = MiniJson.num(chat, "id", 0);
                                p.chatHash = MiniJson.num(chat, "hash", 0);
                            }
                            p.thumb = MiniJson.str(pm, "thumb", null);
                            p.encrypted = pm.containsKey("cx") && pm.get("cx") != null;
                            n.parts.add(p);
                        }
                    }
                }
                nk.put(key(path), n);
            }
        }
        // make sure every parent folder exists, then build child lists
        for (Node n : new ArrayList<>(nk.values())) {
            if (!n.path.equals("/")) ensureParent(nk, n.path);
        }
        Map<String, List<Node>> ch = new HashMap<>();
        for (Node n : nk.values()) {
            if (n.path.equals("/")) continue;
            String pk = key(Vfs.parent(n.path));
            List<Node> list = ch.get(pk);
            if (list == null) {
                list = new ArrayList<>();
                ch.put(pk, list);
            }
            list.add(n);
        }
        byKey.clear();
        byKey.putAll(nk);
        children.clear();
        children.putAll(ch);
    }

    private void ensureParent(Map<String, Node> nk, String path) {
        String par = Vfs.parent(path);
        if (nk.containsKey(key(par))) return;
        Node d = new Node();
        d.path = par;
        d.dir = true;
        d.mtime = System.currentTimeMillis();
        nk.put(key(par), d);
        if (!par.equals("/")) ensureParent(nk, par);
    }

    // ---------- Vfs ----------

    @Override
    public Entry stat(String path) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        Node node = byKey.get(key(n));
        if (node == null) throw new NotFound(path);
        return new Entry(Vfs.base(n), node.dir, node.size, node.mtime);
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        String k = key(n);
        Node node = byKey.get(k);
        if (node == null || !node.dir) throw new NotFound(path);
        List<Entry> out = new ArrayList<>();
        List<Node> kids = children.get(k);
        if (kids != null) {
            for (Node c : kids) {
                out.add(new Entry(Vfs.base(c.path), c.dir, c.size, c.mtime));
            }
        }
        return out;
    }

    @Override
    public InputStream openRead(String path, long offset) throws IOException {
        ensureIndex();
        Node node = byKey.get(key(Vfs.norm(path)));
        if (node == null || node.dir) throw new NotFound(path);
        if (offset < 0) offset = 0;
        if (node.parts == null || node.parts.isEmpty()) return new ByteArrayInputStream(new byte[0]);
        if (node.size > 0 && offset >= node.size) return new ByteArrayInputStream(new byte[0]);
        return new TgInputStream(node, offset);
    }

    @Override
    public synchronized void put(String path, File localFile) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        Node parent = byKey.get(key(Vfs.parent(n)));
        if (parent == null || !parent.dir) throw new NotFound("Folder not found: " + Vfs.parent(n));
        String canon = Vfs.join(parent.path, Vfs.base(n));
        Node ex = byKey.get(key(canon));
        if (ex != null && ex.dir) throw new IOException("A folder with that name exists: " + canon);
        long size = localFile.length();
        if (size <= 0) throw new IOException("Empty files cannot be stored on Telegram");
        List<PartRef> oldRefs = new ArrayList<>();
        Map<String, Object> oldRaw = rawNode(canon);
        if (oldRaw != null) collectParts(oldRaw, oldRefs);
        TgApi.Channel ch = api.findStorageChannel();
        if (ch == null) throw new IOException("Telegram storage channel not found");

        // Same split convention as TeleDrive on Windows: a file above 1.9 GB (Telegram caps a
        // document at 2 GB) becomes several messages named name.parte001, name.parte002, ...
        // with captions "📁 /path (part i/n)"; the index lists them as ONE file with several parts.
        long partLimit = PART_SIZE_BYTES;
        int totalParts = (int) ((size + partLimit - 1) / partLimit);
        boolean multi = totalParts > 1;
        String baseName = Vfs.base(canon);
        String mime = guessMime(baseName);
        List<Object> parts = new ArrayList<>();
        List<Integer> sent = new ArrayList<>();
        try {
            for (int i = 0; i < totalParts; i++) {
                long off = (long) i * partLimit;
                long len = Math.min(partLimit, size - off);
                String partName = multi ? String.format(Locale.US, "%s.parte%03d", baseName, i + 1) : baseName;
                String caption = "\uD83D\uDCC1 " + canon + (multi ? " (part " + (i + 1) + "/" + totalParts + ")" : "");
                int msgId = api.uploadDocumentRange(partName, mime, localFile, off, len, ch.id, ch.accessHash, caption);
                sent.add(msgId);
                Map<String, Object> part = new LinkedHashMap<>();
                part.put("msgId", msgId);
                part.put("size", len);
                Map<String, Object> chat = new LinkedHashMap<>();
                chat.put("type", "channel");
                chat.put("id", Long.toString(ch.id));
                chat.put("hash", Long.toString(ch.accessHash));
                part.put("chat", chat);
                part.put("dono", true);
                parts.add(part);
            }
        } catch (IOException e) {
            // Undo the parts Telegram already accepted, like the desktop uploader does.
            if (!sent.isEmpty()) {
                try { api.deleteMessages("channel", ch.id, ch.accessHash, sent); } catch (Exception ignored) { }
            }
            throw e;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("path", canon);
        node.put("type", "file");
        node.put("size", size);
        node.put("parts", parts);
        node.put("mtime", now);
        node.put("ctime", now);
        List<Object> nodes = rawNodes();
        if (oldRaw != null) nodes.remove(oldRaw);
        nodes.add(node);
        applyDoc(indexDoc);
        commitIndex("upload " + canon);
        deleteTelegramMessages(oldRefs);
        synchronized (locCache) { locCache.clear(); }
    }

    /** Maximum size of one Telegram document part; larger files are split (same value as Windows app). */
    private static final long PART_SIZE_BYTES = 1900L * 1024 * 1024;

    /**
     * Uploads the bytes of a staged file to the storage channel with resumable progress (see
     * {@link TgApi#uploadDocumentResumable}). The drive index is not modified; call
     * {@link #commitUploadedNode(String, long, int)} with the returned message id afterwards.
     */
    public int uploadPartsResumable(String targetPath, File file, TgApi.UploadHandle handle,
                                    TgApi.UploadProgress progress) throws IOException {
        String canon = Vfs.norm(targetPath);
        String name = Vfs.base(canon);
        TgApi.Channel ch = api.findStorageChannel();
        if (ch == null) throw new IOException("Telegram storage channel not found");
        return api.uploadDocumentResumable(name, guessMime(name), file, 0, file.length(), ch.id, ch.accessHash,
                "\uD83D\uDCC1 " + canon, handle, progress);
    }

    /** Adds a file whose bytes were already uploaded by {@link #uploadPartsResumable} to the drive index. */
    public synchronized void commitUploadedNode(String path, long size, int msgId) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        Node parent = byKey.get(key(Vfs.parent(n)));
        if (parent == null || !parent.dir) throw new NotFound("Folder not found: " + Vfs.parent(n));
        String canon = Vfs.join(parent.path, Vfs.base(n));
        Node ex = byKey.get(key(canon));
        if (ex != null && ex.dir) throw new IOException("A folder with that name exists: " + canon);
        TgApi.Channel ch = api.findStorageChannel();
        if (ch == null) throw new IOException("Telegram storage channel not found");
        List<PartRef> oldRefs = new ArrayList<>();
        Map<String, Object> oldRaw = rawNode(canon);
        if (oldRaw != null) collectParts(oldRaw, oldRefs);
        List<Object> parts = new ArrayList<>();
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("msgId", msgId);
        part.put("size", size);
        Map<String, Object> chat = new LinkedHashMap<>();
        chat.put("type", "channel");
        chat.put("id", Long.toString(ch.id));
        chat.put("hash", Long.toString(ch.accessHash));
        part.put("chat", chat);
        part.put("dono", true);
        parts.add(part);
        long now = System.currentTimeMillis();
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("path", canon);
        node.put("type", "file");
        node.put("size", size);
        node.put("parts", parts);
        node.put("mtime", now);
        node.put("ctime", now);
        List<Object> nodes = rawNodes();
        if (oldRaw != null) nodes.remove(oldRaw);
        nodes.add(node);
        applyDoc(indexDoc);
        commitIndex("upload " + canon);
        deleteTelegramMessages(oldRefs);
        synchronized (locCache) { locCache.clear(); }
    }

    /** Creates a folder (and any missing parents) in the Telegram drive; no-op when it exists. */
    public synchronized void ensureDir(String path) throws IOException {
        String n = Vfs.norm(path);
        if (n.equals("/")) return;
        ensureIndex();
        Node ex = byKey.get(key(n));
        if (ex != null) {
            if (!ex.dir) throw new IOException("A file exists where a folder is needed: " + n);
            return;
        }
        String par = Vfs.parent(n);
        if (!par.equals("/")) ensureDir(par);
        mkdir(n);
    }

    @Override
    public synchronized void mkdir(String path) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        if (n.equals("/")) return;
        Node parent = byKey.get(key(Vfs.parent(n)));
        if (parent == null || !parent.dir) throw new NotFound("Folder not found: " + Vfs.parent(n));
        String canon = Vfs.join(parent.path, Vfs.base(n));
        if (byKey.containsKey(key(canon))) throw new IOException("Already exists: " + canon);
        long now = System.currentTimeMillis();
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("path", canon);
        node.put("type", "dir");
        node.put("mtime", now);
        node.put("ctime", now);
        rawNodes().add(node);
        applyDoc(indexDoc);
        commitIndex("mkdir " + canon);
    }

    @Override
    public synchronized void delete(String path) throws IOException {
        ensureIndex();
        String n = Vfs.norm(path);
        if (n.equals("/")) throw new Denied("Cannot delete the Telegram root");
        Node node = byKey.get(key(n));
        if (node == null) throw new NotFound(path);
        String baseKey = key(node.path);
        String pre = baseKey + "/";
        List<Object> toRemove = new ArrayList<>();
        List<PartRef> refs = new ArrayList<>();
        for (Object o : rawNodes()) {
            Map<String, Object> m = MiniJson.asObject(o);
            if (m == null) continue;
            String pk = key(MiniJson.str(m, "path", "/"));
            if (pk.equals(baseKey) || pk.startsWith(pre)) {
                collectParts(m, refs);
                toRemove.add(m);
            }
        }
        rawNodes().removeAll(toRemove);
        applyDoc(indexDoc);
        commitIndex("delete " + n);
        deleteTelegramMessages(refs);
        synchronized (locCache) { locCache.clear(); }
    }

    @Override
    public synchronized void rename(String from, String to) throws IOException {
        ensureIndex();
        String f = Vfs.norm(from), t = Vfs.norm(to);
        Node src = byKey.get(key(f));
        if (src == null) throw new NotFound(from);
        if (src.path.equals("/")) throw new Denied("Cannot rename the Telegram root");
        Node parent = byKey.get(key(Vfs.parent(t)));
        if (parent == null || !parent.dir) throw new NotFound("Folder not found: " + Vfs.parent(t));
        String target = Vfs.join(parent.path, Vfs.base(t));
        String targetKey = key(target);
        if (targetKey.equals(key(src.path))) return;
        if (targetKey.startsWith(key(src.path) + "/")) throw new IOException("Cannot move a folder into itself");
        // remove an existing destination (overwrite)
        List<PartRef> refs = new ArrayList<>();
        List<Object> toRemove = new ArrayList<>();
        String tkPre = targetKey + "/";
        for (Object o : rawNodes()) {
            Map<String, Object> m = MiniJson.asObject(o);
            if (m == null) continue;
            String pk = key(MiniJson.str(m, "path", "/"));
            if (pk.equals(targetKey) || pk.startsWith(tkPre)) {
                collectParts(m, refs);
                toRemove.add(m);
            }
        }
        if (!toRemove.isEmpty()) rawNodes().removeAll(toRemove);
        // move the source subtree
        String srcPath = src.path;
        String srcKey = key(srcPath);
        String srcPre = srcKey + "/";
        for (Object o : new ArrayList<>(rawNodes())) {
            Map<String, Object> m = MiniJson.asObject(o);
            if (m == null) continue;
            String p = MiniJson.str(m, "path", "/");
            String pk = key(p);
            if (pk.equals(srcKey)) {
                m.put("path", target);
            } else if (pk.startsWith(srcPre)) {
                m.put("path", target + p.substring(srcPath.length()));
            }
        }
        applyDoc(indexDoc);
        commitIndex("rename " + f + " -> " + target);
        deleteTelegramMessages(refs);
        synchronized (locCache) { locCache.clear(); }
    }

    @Override
    public File localFile(String path) {
        return null;
    }

    // ---------- index mutation helpers ----------

    private static final class PartRef {
        String chatType;
        long chatId;
        long chatHash;
        int msgId;
    }

    private List<Object> rawNodes() {
        List<Object> nodes = indexDoc == null ? null : MiniJson.asList(indexDoc.get("nodes"));
        if (nodes == null) {
            nodes = new ArrayList<>();
            if (indexDoc != null) indexDoc.put("nodes", nodes);
        }
        return nodes;
    }

    private Map<String, Object> rawNode(String path) {
        String k = key(path);
        for (Object o : rawNodes()) {
            Map<String, Object> m = MiniJson.asObject(o);
            if (m == null) continue;
            if (key(MiniJson.str(m, "path", "/")).equals(k)) return m;
        }
        return null;
    }

    private static void collectParts(Map<String, Object> rawNode, List<PartRef> out) {
        if (rawNode == null) return;
        List<Object> parts = MiniJson.asList(rawNode.get("parts"));
        if (parts == null) return;
        for (Object po : parts) {
            Map<String, Object> pm = MiniJson.asObject(po);
            if (pm == null) continue;
            PartRef r = new PartRef();
            r.msgId = (int) MiniJson.num(pm, "msgId", 0);
            Map<String, Object> chat = MiniJson.asObject(pm.get("chat"));
            if (chat != null) {
                r.chatType = MiniJson.str(chat, "type", "channel");
                r.chatId = MiniJson.num(chat, "id", 0);
                r.chatHash = MiniJson.num(chat, "hash", 0);
            }
            out.add(r);
        }
    }

    private void deleteTelegramMessages(List<PartRef> refs) {
        if (refs == null || refs.isEmpty()) return;
        Map<String, List<Integer>> groups = new HashMap<>();
        Map<String, PartRef> meta = new HashMap<>();
        for (PartRef r : refs) {
            if (r.msgId <= 0) continue;
            String gk = (r.chatType == null ? "channel" : r.chatType) + ":" + r.chatId + ":" + r.chatHash;
            List<Integer> l = groups.get(gk);
            if (l == null) {
                l = new ArrayList<>();
                groups.put(gk, l);
                meta.put(gk, r);
            }
            l.add(r.msgId);
        }
        for (Map.Entry<String, List<Integer>> e : groups.entrySet()) {
            PartRef r = meta.get(e.getKey());
            try {
                api.deleteMessages(r.chatType == null ? "channel" : r.chatType, r.chatId, r.chatHash, e.getValue());
            } catch (Exception ex) {
                log.log("Telegram: could not delete old message(s): " + ex.getMessage());
            }
        }
    }

    /** Uploads the updated index to the channel as a new pinned teledisco-indice.json message. */
    private void commitIndex(String reason) throws IOException {
        TgApi.Channel ch = api.findStorageChannel();
        if (ch == null) throw new IOException("Telegram storage channel not found");
        long rev = MiniJson.num(indexDoc, "rev", 0) + 1;
        indexDoc.put("rev", rev);
        indexDoc.put("savedAt", System.currentTimeMillis());
        byte[] json = MiniJson.stringify(indexDoc).getBytes(StandardCharsets.UTF_8);
        try {
            int msgId = api.uploadDocument(TgApi.INDEX_FILE_NAME, "application/json", json, ch.id, ch.accessHash,
                    TgApi.CHANNEL_MARK + " index rev " + rev);
            try {
                api.pinMessage(ch.id, ch.accessHash, msgId);
            } catch (Exception e) {
                log.log("Telegram: could not pin index message: " + e.getMessage());
            }
        } catch (IOException e) {
            // Could not persist: drop in-memory state so the next access reloads the real index.
            invalidate();
            throw e;
        }
        loadedAt = System.currentTimeMillis();
        log.log("Telegram: drive index saved (" + reason + ", rev " + rev + ", " + json.length + " bytes)");
    }

    private static String guessMime(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        switch (ext) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "mp4": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "mov": return "video/quicktime";
            case "avi": return "video/x-msvideo";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "ogg": case "opus": return "audio/ogg";
            case "flac": return "audio/flac";
            case "wav": return "audio/wav";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "txt": return "text/plain";
            case "json": return "application/json";
            case "apk": return "application/vnd.android.package-archive";
            case "exe": return "application/vnd.microsoft.portable-executable";
            case "iso": return "application/x-iso9660-image";
            case "doc": return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls": return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "epub": return "application/epub+zip";
            default: return "application/octet-stream";
        }
    }

    private static String locKey(Part p) {
        return (p.hasChat ? p.chatType + ":" + p.chatId : "main") + ":" + p.msgId + ":" + (p.thumb == null ? "" : p.thumb);
    }

    private TgApi.Loc locFor(Part p) throws IOException {
        String k = locKey(p);
        synchronized (locCache) {
            TgApi.Loc l = locCache.get(k);
            if (l != null) return l;
        }
        String ct = p.chatType;
        long cid = p.chatId;
        long chash = p.chatHash;
        if (!p.hasChat) {
            TgApi.Channel ch = api.findStorageChannel();
            if (ch == null) throw new IOException("Telegram storage channel not found");
            ct = "channel";
            cid = ch.id;
            chash = ch.accessHash;
        }
        TgApi.Loc l = api.resolvePart(ct, cid, chash, p.msgId, p.thumb);
        synchronized (locCache) {
            if (locCache.size() > 1000) locCache.clear();
            locCache.put(k, l);
        }
        return l;
    }

    /** Streams a file part by part, fetching 512 KiB chunks from Telegram as needed. */
    private final class TgInputStream extends InputStream {
        private final Node node;
        private int partIdx;
        private long partPos;
        private byte[] buf;
        private int bufPos;
        private boolean bufEndsPart;
        private boolean eof;

        TgInputStream(Node node, long offset) {
            this.node = node;
            long off = offset;
            int idx = 0;
            List<Part> parts = node.parts;
            while (idx < parts.size()) {
                long ps = parts.get(idx).size;
                if (ps <= 0) break;
                if (off < ps) break;
                off -= ps;
                idx++;
            }
            this.partIdx = idx;
            this.partPos = off;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (true) {
                if (buf != null && bufPos < buf.length) {
                    int n = Math.min(len, buf.length - bufPos);
                    System.arraycopy(buf, bufPos, b, off, n);
                    bufPos += n;
                    partPos += n;
                    return n;
                }
                if (buf != null) {
                    buf = null;
                    if (bufEndsPart) {
                        partIdx++;
                        partPos = 0;
                        bufEndsPart = false;
                    }
                }
                if (eof) return -1;
                fetchChunk();
            }
        }

        private void fetchChunk() throws IOException {
            List<Part> parts = node.parts;
            while (partIdx < parts.size()) {
                Part p = parts.get(partIdx);
                long partSize = p.size;
                if (partSize > 0 && partPos >= partSize) {
                    partIdx++;
                    partPos = 0;
                    continue;
                }
                if (p.encrypted) throw new IOException("This Telegram file is encrypted; decrypting is not supported on the phone");
                TgApi.Loc loc = locFor(p);
                long chunkStart = (partPos / TgApi.CHUNK) * TgApi.CHUNK;
                int want = TgApi.CHUNK; // must stay 4096-aligned for upload.getFile
                byte[] data;
                try {
                    data = api.getFileBytes(loc, chunkStart, want);
                } catch (TgApi.FileRefExpired fre) {
                    synchronized (locCache) {
                        locCache.remove(locKey(p));
                    }
                    TgApi.Loc fresh = locFor(p);
                    data = api.getFileBytes(fresh, chunkStart, want);
                }
                if (data == null) data = new byte[0];
                if (data.length == 0) {
                    partIdx++;
                    partPos = 0;
                    continue;
                }
                int skip = (int) (partPos - chunkStart);
                if (skip >= data.length) {
                    partPos = chunkStart + data.length;
                    if (partSize > 0 && partPos >= partSize) {
                        partIdx++;
                        partPos = 0;
                    }
                    continue;
                }
                buf = data;
                bufPos = skip;
                bufEndsPart = data.length < want || (partSize > 0 && chunkStart + data.length >= partSize);
                return;
            }
            eof = true;
        }
    }
}
