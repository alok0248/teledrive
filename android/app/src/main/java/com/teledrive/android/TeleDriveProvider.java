package com.teledrive.android;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import com.teledrive.android.core.ActivityGate;
import com.teledrive.android.core.Vfs;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * System-level drive mount: exposes every configured FTP/SMB profile as a storage provider
 * (Storage Access Framework), so Android's Files app and any document-aware app can browse,
 * read, write, rename and delete files on the mounted remote drives.
 */
public class TeleDriveProvider extends DocumentsProvider {

    public static final String AUTHORITY = "com.teledrive.android.documents";

    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES
    };
    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE
    };

    private static class Pending {
        String id;
        String profileId;
        String targetPath;
        String name;
        File file;
        volatile boolean uploading;
    }

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final ExecutorService exec = Executors.newCachedThreadPool();

    @Override
    public boolean onCreate() {
        return true;
    }

    private Config cfg() {
        return Config.load(getContext());
    }

    private File pendingDir() {
        File d = new File(getContext().getCacheDir(), "provider-pending");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static class RowMap {
        final Map<String, Object> values = new HashMap<>();
        RowMap put(String k, Object v) { values.put(k, v); return this; }
    }

    private static Cursor toCursor(String[] projection, String[] defaults, List<RowMap> rows) {
        String[] cols = projection != null ? projection : defaults;
        MatrixCursor c = new MatrixCursor(cols);
        for (RowMap rm : rows) {
            Object[] vals = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) vals[i] = rm.values.get(cols[i]);
            c.addRow(vals);
        }
        return c;
    }

    private static String mimeOf(String name, boolean dir) {
        if (dir) return Document.MIME_TYPE_DIR;
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.US);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null && !m.isEmpty()) return m;
        }
        return "application/octet-stream";
    }

    private static final String TG_ROOT = "telegram";
    private static final String TG_PREFIX = "tg:";

    private static boolean isTelegramRootId(String rootId) {
        return rootId != null && (TG_ROOT.equals(rootId) || rootId.startsWith(TG_PREFIX));
    }

    private String accountIdOf(String rootId) {
        return rootId != null && rootId.startsWith(TG_PREFIX) ? rootId.substring(TG_PREFIX.length()) : null;
    }

    private Config.TgAccount accountForRoot(String rootId) {
        String id = accountIdOf(rootId);
        if (id != null) return cfg().tgAccountById(id);
        for (Config.TgAccount a : cfg().tgAccounts) if (a.linked()) return a;
        return null;
    }

    private String accountFolderFor(String rootId) {
        Config.TgAccount a = accountForRoot(rootId);
        return a == null ? "Telegram" : Config.folderNameOf(a);
    }

    private static String docId(String profileId, String path) {
        return profileId + "|" + Vfs.norm(path);
    }

    private static boolean isReadOnlyRoot(String rootId) {
        return false;
    }

    /** Resolves a document id prefix to its backend: a Telegram account drive or a configured profile. */
    private Vfs vfsFor(String rootId) {
        if (TG_ROOT.equals(rootId)) return MountRegistry.telegram(getContext());
        if (rootId != null && rootId.startsWith(TG_PREFIX)) {
            Config.TgAccount a = cfg().tgAccountById(rootId.substring(TG_PREFIX.length()));
            return a == null ? null : MountRegistry.telegram(getContext(), a);
        }
        Config.Profile p = cfg().profileById(rootId);
        return p == null ? null : MountRegistry.get(p);
    }

    // ---------- roots ----------

    @Override
    public Cursor queryRoots(String[] projection) {
        List<RowMap> rows = new ArrayList<>();
        Config cfg = cfg();
        for (Config.Profile p : cfg.profiles) {
            if (!p.mount) continue;
            String title = p.name == null || p.name.trim().isEmpty() ? p.host : p.name;
            rows.add(new RowMap()
                    .put(Root.COLUMN_ROOT_ID, p.id)
                    .put(Root.COLUMN_DOCUMENT_ID, docId(p.id, "/"))
                    .put(Root.COLUMN_TITLE, title + " (" + ("smb".equalsIgnoreCase(p.protocol) ? "SMB" : "FTP") + ")")
                    .put(Root.COLUMN_SUMMARY, p.host + ":" + p.port + "  " + p.root)
                    .put(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD)
                    .put(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                    .put(Root.COLUMN_AVAILABLE_BYTES, 1024L * 1024 * 1024));
        }
        boolean anyAccount = false;
        for (Config.TgAccount a : cfg.tgAccounts) {
            anyAccount = true;
            if (MountRegistry.telegram(getContext(), a) == null) continue;
            String folder = Config.folderNameOf(a);
            rows.add(new RowMap()
                    .put(Root.COLUMN_ROOT_ID, TG_PREFIX + a.id)
                    .put(Root.COLUMN_DOCUMENT_ID, docId(TG_PREFIX + a.id, "/"))
                    .put(Root.COLUMN_TITLE, folder)
                    .put(Root.COLUMN_SUMMARY, a.label() + " \u00B7 Telegram drive (TeleDrive)")
                    .put(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_SUPPORTS_SEARCH)
                    .put(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                    .put(Root.COLUMN_AVAILABLE_BYTES, 1024L * 1024 * 1024));
        }
        if (!anyAccount && MountRegistry.telegram(getContext()) != null) {
            rows.add(new RowMap()
                    .put(Root.COLUMN_ROOT_ID, TG_ROOT)
                    .put(Root.COLUMN_DOCUMENT_ID, docId(TG_ROOT, "/"))
                    .put(Root.COLUMN_TITLE, "Telegram")
                    .put(Root.COLUMN_SUMMARY, "Telegram drive (TeleDrive)")
                    .put(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_SUPPORTS_SEARCH)
                    .put(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                    .put(Root.COLUMN_AVAILABLE_BYTES, 1024L * 1024 * 1024));
        }
        return toCursor(projection, DEFAULT_ROOT_PROJECTION, rows);
    }

    // ---------- documents ----------

    private RowMap remoteRow(String profileId, String path, Vfs.Entry st) {
        String name = path.equals("/") ? rootTitle(profileId) : Vfs.base(path);
        boolean ro = isReadOnlyRoot(profileId);
        int flags;
        if (ro) flags = 0;
        else if (st.dir) flags = Document.FLAG_DIR_SUPPORTS_CREATE;
        else flags = Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        return new RowMap()
                .put(Document.COLUMN_DOCUMENT_ID, docId(profileId, path))
                .put(Document.COLUMN_MIME_TYPE, mimeOf(name, st.dir))
                .put(Document.COLUMN_DISPLAY_NAME, name)
                .put(Document.COLUMN_LAST_MODIFIED, st.mtime)
                .put(Document.COLUMN_FLAGS, flags)
                .put(Document.COLUMN_SIZE, st.size);
    }

    private String rootTitle(String rootId) {
        if (isTelegramRootId(rootId)) return accountFolderFor(rootId);
        Config.Profile p = cfg().profileById(rootId);
        if (p == null) return "TeleDrive";
        return p.name == null || p.name.trim().isEmpty() ? p.host : p.name;
    }

    private String profileName(String profileId) {
        Config.Profile p = cfg().profileById(profileId);
        if (p == null) return "TeleDrive";
        return p.name == null || p.name.trim().isEmpty() ? p.host : p.name;
    }

    private RowMap pendingRow(Pending pend) {
        return new RowMap()
                .put(Document.COLUMN_DOCUMENT_ID, "pending|" + pend.id)
                .put(Document.COLUMN_MIME_TYPE, mimeOf(pend.name, false))
                .put(Document.COLUMN_DISPLAY_NAME, pend.name)
                .put(Document.COLUMN_LAST_MODIFIED, pend.file.lastModified())
                .put(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_RENAME)
                .put(Document.COLUMN_SIZE, pend.file.length());
    }

    private RowMap documentRow(String documentId) {
        if (documentId == null) return null;
        if (documentId.startsWith("pending|")) {
            Pending pend = pending.get(documentId.substring("pending|".length()));
            return pend == null ? null : pendingRow(pend);
        }
        int sep = documentId.indexOf('|');
        if (sep <= 0) return null;
        String profileId = documentId.substring(0, sep);
        String path = Vfs.norm(documentId.substring(sep + 1));
        Vfs vfs = vfsFor(profileId);
        if (vfs == null) return null;
        try {
            Vfs.Entry st = vfs.stat(path);
            return remoteRow(profileId, path, st);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        RowMap row = documentRow(documentId);
        if (row == null) throw new FileNotFoundException(documentId);
        List<RowMap> list = new ArrayList<>();
        list.add(row);
        return toCursor(projection, DEFAULT_DOCUMENT_PROJECTION, list);
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) throws FileNotFoundException {
        if (parentDocumentId == null || !parentDocumentId.contains("|")) throw new FileNotFoundException(parentDocumentId);
        int sep = parentDocumentId.indexOf('|');
        String profileId = parentDocumentId.substring(0, sep);
        String path = Vfs.norm(parentDocumentId.substring(sep + 1));
        Vfs vfs = vfsFor(profileId);
        if (vfs == null) throw new FileNotFoundException(parentDocumentId);
        ActivityGate.folderUsed();
        boolean ro = isReadOnlyRoot(profileId);
        List<RowMap> rows = new ArrayList<>();
        try {
            for (Vfs.Entry e : vfs.list(path)) {
                RowMap r = new RowMap()
                        .put(Document.COLUMN_DOCUMENT_ID, docId(profileId, Vfs.join(path, e.name)))
                        .put(Document.COLUMN_MIME_TYPE, mimeOf(e.name, e.dir))
                        .put(Document.COLUMN_DISPLAY_NAME, e.name)
                        .put(Document.COLUMN_LAST_MODIFIED, e.mtime)
                        .put(Document.COLUMN_FLAGS, ro ? 0 : (e.dir ? Document.FLAG_DIR_SUPPORTS_CREATE
                                : (Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME)))
                        .put(Document.COLUMN_SIZE, e.size);
                rows.add(r);
            }
        } catch (Exception e) {
            throw new FileNotFoundException("Cannot list " + path + ": " + e.getMessage());
        }
        if (!ro) {
            // include locally staged files (created/written through this provider, upload in background)
            for (Pending pend : pending.values()) {
                if (!pend.profileId.equals(profileId)) continue;
                if (Vfs.parent(pend.targetPath).equalsIgnoreCase(path)) {
                    rows.add(pendingRow(pend));
                }
            }
            scheduleUploads(profileId);
        }
        return toCursor(projection, DEFAULT_DOCUMENT_PROJECTION, rows);
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (documentId.startsWith("pending|")) {
            Pending pend = pending.get(documentId.substring("pending|".length()));
            if (pend == null) throw new FileNotFoundException(documentId);
            try {
                return ParcelFileDescriptor.open(pend.file, parseMode(mode));
            } catch (Exception e) {
                throw new FileNotFoundException(e.getMessage());
            }
        }
        int sep = documentId.indexOf('|');
        if (sep <= 0) throw new FileNotFoundException(documentId);
        final String profileId = documentId.substring(0, sep);
        final String path = Vfs.norm(documentId.substring(sep + 1));
        final Vfs vfs = vfsFor(profileId);
        if (vfs == null) throw new FileNotFoundException(documentId);

        boolean wantsWrite = mode != null && mode.contains("w");
        if (wantsWrite) {
            if (isReadOnlyRoot(profileId)) throw new FileNotFoundException("Telegram folder is read-only");
            try {
                // Stage a local copy: on close/next listing it is uploaded back to the remote drive.
                String name = Vfs.base(path);
                File tmp = File.createTempFile("edit-", ".tmp", pendingDir());
                try {
                    if (vfs.stat(path).size > 0) {
                        try (ActivityGate.Lease lease = ActivityGate.beginRead();
                             InputStream in = vfs.openRead(path, 0);
                             OutputStream out = new FileOutputStream(tmp)) {
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                lease.touch();
                                out.write(buf, 0, n);
                            }
                        }
                    }
                } catch (Exception ignored) { }
                Pending pend = new Pending();
                pend.id = UUID.randomUUID().toString();
                pend.profileId = profileId;
                pend.targetPath = path;
                pend.name = name;
                pend.file = tmp;
                pending.put(pend.id, pend);
                scheduleUploads(profileId);
                return ParcelFileDescriptor.open(tmp, parseMode(mode));
            } catch (Exception e) {
                throw new FileNotFoundException(e.getMessage());
            }
        }

        // Read: stream through a pipe so the file is available immediately.
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor readEnd = pipe[0];
            final ParcelFileDescriptor writeEnd = pipe[1];
            exec.execute(() -> {
                try (ActivityGate.Lease lease = ActivityGate.beginRead();
                     InputStream in = vfs.openRead(path, 0);
                     OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        lease.touch();
                        out.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                    try { writeEnd.close(); } catch (Exception ignored2) { }
                }
            });
            return readEnd;
        } catch (Exception e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static int parseMode(String mode) {
        String m = mode == null ? "r" : mode;
        if (m.equals("r")) return ParcelFileDescriptor.MODE_READ_ONLY;
        if (m.equals("w") || m.equals("wt")) return ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        if (m.equals("rw")) return ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
        if (m.equals("rwt")) return ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        return ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName) throws FileNotFoundException {
        if (parentDocumentId == null || !parentDocumentId.contains("|")) throw new FileNotFoundException(parentDocumentId);
        int sep = parentDocumentId.indexOf('|');
        String profileId = parentDocumentId.substring(0, sep);
        if (isReadOnlyRoot(profileId)) throw new FileNotFoundException("Telegram folder is read-only");
        String parentPath = Vfs.norm(parentDocumentId.substring(sep + 1));
        if (displayName == null || displayName.trim().isEmpty()) displayName = "New file";
        String target = Vfs.join(parentPath, displayName);
        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            try {
                Vfs vfs = vfsFor(profileId);
                if (vfs == null) throw new FileNotFoundException(parentDocumentId);
                vfs.mkdir(target);
                return docId(profileId, target);
            } catch (Exception e) {
                throw new FileNotFoundException(e.getMessage());
            }
        }
        try {
            File dir = pendingDir();
            File tmp = File.createTempFile("new-", ".tmp", dir);
            Pending pend = new Pending();
            pend.id = UUID.randomUUID().toString();
            pend.profileId = profileId;
            pend.targetPath = target;
            pend.name = displayName;
            pend.file = tmp;
            pending.put(pend.id, pend);
            return "pending|" + pend.id;
        } catch (Exception e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        if (documentId.startsWith("pending|")) {
            Pending pend = pending.remove(documentId.substring("pending|".length()));
            if (pend != null) { try { pend.file.delete(); } catch (Exception ignored) { } }
            return;
        }
        int sep = documentId.indexOf('|');
        if (sep <= 0) throw new FileNotFoundException(documentId);
        String profileId = documentId.substring(0, sep);
        String path = Vfs.norm(documentId.substring(sep + 1));
        if (isReadOnlyRoot(profileId)) throw new FileNotFoundException("Telegram folder is read-only");
        Vfs vfs = vfsFor(profileId);
        if (vfs == null) throw new FileNotFoundException(documentId);
        try {
            vfs.delete(path);
        } catch (Exception e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        if (displayName == null || displayName.trim().isEmpty()) throw new FileNotFoundException("Empty name");
        if (documentId.startsWith("pending|")) {
            Pending pend = pending.get(documentId.substring("pending|".length()));
            if (pend == null) throw new FileNotFoundException(documentId);
            String dir = Vfs.parent(pend.targetPath);
            pend.targetPath = Vfs.join(dir, displayName);
            pend.name = displayName;
            return documentId;
        }
        int sep = documentId.indexOf('|');
        if (sep <= 0) throw new FileNotFoundException(documentId);
        String profileId = documentId.substring(0, sep);
        String path = Vfs.norm(documentId.substring(sep + 1));
        if (isReadOnlyRoot(profileId)) throw new FileNotFoundException("Telegram folder is read-only");
        Vfs vfs = vfsFor(profileId);
        if (vfs == null) throw new FileNotFoundException(documentId);
        String newPath = Vfs.join(Vfs.parent(path), displayName);
        try {
            vfs.rename(path, newPath);
            return docId(profileId, newPath);
        } catch (Exception e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (parentDocumentId == null || documentId == null) return false;
        if (!parentDocumentId.contains("|") || !documentId.contains("|")) return false;
        String pp = parentDocumentId.substring(0, parentDocumentId.indexOf('|'));
        String pc = parentDocumentId.substring(parentDocumentId.indexOf('|') + 1);
        String cp = documentId.substring(0, documentId.indexOf('|'));
        String cc = documentId.substring(documentId.indexOf('|') + 1);
        if (!pp.equals(cp)) return false;
        String pn = Vfs.norm(pc), cn = Vfs.norm(cc);
        if (pn.equals("/")) return true;
        return cn.equals(pn) || cn.startsWith(pn + "/");
    }

    @Override
    public Cursor querySearchDocuments(String rootId, String query, String[] projection) {
        List<RowMap> rows = new ArrayList<>();
        Vfs vfs = vfsFor(rootId);
        if (vfs != null && query != null && !query.trim().isEmpty()) {
            searchInto(rootId, vfs, "/", query.toLowerCase(Locale.US), rows, 0);
        }
        return toCursor(projection, DEFAULT_DOCUMENT_PROJECTION, rows);
    }

    private void searchInto(String rootId, Vfs vfs, String path, String q, List<RowMap> rows, int depth) {
        if (depth > 4 || rows.size() >= 100) return;
        try {
            for (Vfs.Entry e : vfs.list(path)) {
                String full = Vfs.join(path, e.name);
                if (e.name.toLowerCase(Locale.US).contains(q)) {
                    rows.add(remoteRow(rootId, full, e));
                }
                if (e.dir) searchInto(rootId, vfs, full, q, rows, depth + 1);
            }
        } catch (Exception ignored) { }
    }

    // ---------- staged upload ----------

    private void scheduleUploads(String profileId) {
        for (final Pending pend : pending.values()) {
            if (!pend.profileId.equals(profileId)) continue;
            if (pend.uploading) continue;
            if (System.currentTimeMillis() - pend.file.lastModified() < 1200) continue;
            pend.uploading = true;
            exec.execute(() -> {
                try {
                    if (isTelegramRootId(pend.profileId)) {
                        // Files created through the Telegram drive in file manager apps are staged in
                        // the local staging folder and uploaded by the resumable background queue.
                        UploadQueue.init(getContext());
                        String folder = accountFolderFor(pend.profileId);
                        UploadQueue.stageFromFile(getContext(), Vfs.join("/" + folder, pend.targetPath), pend.file, true);
                        pending.remove(pend.id);
                        if (!AppState.serviceRunning) {
                            try { TeleDriveService.start(getContext()); } catch (Exception ignored) { }
                        }
                        return;
                    }
                    Vfs vfs = vfsFor(pend.profileId);
                    if (vfs == null) { pending.remove(pend.id); return; }
                    vfs.put(pend.targetPath, pend.file);
                    pending.remove(pend.id);
                    try { pend.file.delete(); } catch (Exception ignored) { }
                } catch (Exception e) {
                    pend.uploading = false;
                }
            });
        }
    }
}
