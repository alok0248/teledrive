package com.teledrive.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.teledrive.android.core.ActivityGate;
import com.teledrive.android.core.LocalVfs;
import com.teledrive.android.core.QrCodec;
import com.teledrive.android.core.ShareUser;
import com.teledrive.android.core.TgQrLogin;
import com.teledrive.android.core.Vfs;
import com.teledrive.android.core.VfsRouter;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * TeleDrive for Android: standalone drive mount + network sharing.
 * Tabs: Files (browse mounted drives/local), Mounts (FTP/SMB profiles + QR login),
 * Share (FTP/SMB servers, local storage, accounts & permissions), Status, Settings (API keys, QR).
 */
public class MainActivity extends Activity {

    private static final int REQ_SAVE = 101;
    private static final int REQ_OPEN_DOC = 102;
    private static final int REQ_QR = 103;
    private static final int REQ_NOTIF = 104;
    private static final int REQ_PERM = 105;

    private Config cfg;
    private ExecutorService exec;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private StreamServer streamServer;

    private LinearLayout root;
    private LinearLayout content;
    private TextView headerStatus;
    private final TextView[] navIcons = new TextView[5];
    private final TextView[] navLabels = new TextView[5];
    private final View[] tabViews = new View[5];
    private int tab = 0;
    private int filesTabIndex = 0;

    // Files tab
    private VfsRouter filesRouter;
    private String filesPath = "/";
    private final List<Vfs.Entry> files = new ArrayList<>();
    private final List<UploadQueue.Job> pendingUploads = new ArrayList<>();
    private FilesAdapter filesAdapter;
    private TextView filesPathText, filesStatus;
    private ListView filesList;
    private String pendingDownloadPath;
    private String pendingDownloadName;

    // Mounts / Share (rebuilt on demand)
    private LinearLayout mountsBox, shareBox;

    // Status tab
    private TextView statusText, sessionsText, peersText, logsText;
    private TextView settingsDevice;

    // Telegram accounts (Settings tab)
    private LinearLayout tgAccountsBox;

    // Telegram QR login
    private AlertDialog tgDialog;
    private ImageView tgQrImage;
    private TextView tgQrInfo, tgQrStatus;
    private TgQrLogin tgLogin;
    private String tgQrUrl;

    // progress
    private AlertDialog progressDialog;
    private ProgressBar progressBar;
    private TextView progressText;
    private volatile boolean progressCancelled;
    private long lastProgressAt;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateHeader();
            if (tab == 3) refreshStatus();
            if (tab == 0 && filesAdapter != null && cfg != null && cfg.showPendingUploads && isTelegramPath(filesPath)) {
                String sigBefore = pendingUiSig();
                loadPendingForCurrentFolder();
                if (!sigBefore.equals(pendingUiSig())) filesAdapter.notifyDataSetChanged();
            }
            if (tab == 2) updateShareStatusTexts();
            if (tab == 4 && tabViews[4] != null) {
                refreshBgStatus();
                refreshBackups();
                refreshUploads();
            }
            handler.postDelayed(this, 2000);
        }
    };

    private TextView shareServiceText, shareFtpStatus, shareSmbStatus, shareS3Status, shareLocalPath;
    private EditText shareFtpPort, shareSmbPort, shareS3Port;
    private File pendingUpdateApk;

    // Theme (auto = follow system, light, dark)
    private boolean dark;
    private static int reopenTab = -1;

    // Background operation / Telegram backup & sync / upload queue (Settings tab)
    private Switch bgToggle;
    private TextView bgStatusText, syncSummaryText;
    private LinearLayout backupListBox, conflictBox, uploadsBox;
    private TextView uploadsSummaryText;
    private final Map<String, TextView> backupStatusViews = new LinkedHashMap<>();
    private final Map<String, TextView> jobProgressViews = new LinkedHashMap<>();
    private final Map<String, Button> jobRetryViews = new LinkedHashMap<>();
    // null = force a rebuild (an empty-string signature would equal an empty list's signature)
    private String backupUiSig = null;
    private String conflictUiSig = null;
    private String uploadsUiSig = null;

    static final String[] POLICY_VALUES = {"both", "telegram", "local"};
    static final String[] POLICY_LABELS = {
            "Telegram + local (two-way sync)",
            "Telegram only (upload, remove local copy)",
            "Local only (download from Telegram, keep on phone)"
    };
    static final String[] POLICY_SHORT = {"both", "Telegram only", "Local only"};
    static final String[] POLICY_DESCRIPTIONS = {
            "Store on both Telegram and this phone. New or changed files are uploaded and downloaded automatically. Deletions are mirrored. If the same file changes on both sides, TeleDrive asks you which version to keep.",
            "Store only on Telegram. Files added or changed on this phone are uploaded to Telegram and the local copy is removed after the upload is verified.",
            "Store only on this phone. Files added in the Telegram folder are downloaded to this phone and the Telegram copy is removed after the download is verified. Local files are not uploaded."
    };

    // ---------- theme palette ----------

    private int colBg() { return dark ? 0xFF0E1418 : 0xFFF2F5F9; }
    private int colFg() { return dark ? 0xFFE9EFF4 : 0xFF0F1B24; }
    private int colSub() { return dark ? 0xFF93A4B1 : 0xFF6B7A88; }
    private int colLabel() { return dark ? 0xFFB4C2CD : 0xFF3D4A56; }
    private int colNote() { return dark ? 0xFF8B9AA6 : 0xFF67757F; }
    private int colBar() { return dark ? 0xFF12191F : 0xFFFFFFFF; }
    private int colDivider() { return dark ? 0xFF22303A : 0xFFE3E9EF; }
    private int colCard() { return dark ? 0xFF16212B : 0xFFFFFFFF; }
    private int colCardTg() { return dark ? 0xFF12262F : 0xFFEAF6FC; }
    private int colBorder() { return dark ? 0xFF24333F : 0xFFE2E8EE; }
    private int colButtonBg() { return dark ? 0xFF1E2D39 : 0xFFE9F3FA; }
    private int colButtonFg() { return dark ? 0xFF7CCBF0 : 0xFF1574A8; }
    private int colDanger() { return dark ? 0xFFFF7A7A : 0xFFC23B3B; }
    private int colDangerBg() { return dark ? 0xFF3A2224 : 0xFFFDECEC; }
    private int colSuccess() { return dark ? 0xFF6FD39A : 0xFF1E8E5A; }
    private int colInputBg() { return dark ? 0xFF1A2530 : 0xFFF3F6FA; }
    private int colAccent() { return dark ? 0xFF5CC0EE : 0xFF1D8BC4; }
    private int colTabOff() { return dark ? 0xFF93A4B1 : 0xFF6B7A88; }
    private static final int COL_PRIMARY = 0xFF2AABEE;

    private boolean resolveDarkTheme(Config c) {
        String mode = c.theme == null ? "auto" : c.theme.trim().toLowerCase(Locale.ROOT);
        if ("dark".equals(mode)) return true;
        if ("light".equals(mode)) return false;
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Config c0 = Config.load(this);
        dark = resolveDarkTheme(c0);
        setTheme(dark ? R.style.AppTheme_Dark : R.style.AppTheme);
        AppState.init(this);
        cfg = AppState.cfg(this);
        UploadQueue.init(this);
        SyncEngine.init(this);
        exec = Executors.newSingleThreadExecutor();
        streamServer = new StreamServer(() -> filesRouter);
        setContentView(buildUi());
        if ((cfg.ftpEnabled || cfg.smbEnabled || cfg.s3Enabled || cfg.backgroundEnabled || !cfg.backups.isEmpty() || UploadQueue.count() > 0) && !AppState.serviceRunning) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF); } catch (Exception ignored) { }
            }
            TeleDriveService.start(this);
        }
        selectTab(0);
        if (reopenTab >= 0) {
            int t = reopenTab;
            reopenTab = -1;
            selectTab(t);
        }
        handler.post(tick);
        handler.postDelayed(() -> checkForUpdates(false), 2500);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(tick);
        try { cancelTelegramQrLogin(); } catch (Exception ignored) { }
        try { streamServer.stop(); } catch (Exception ignored) { }
        if (exec != null) exec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Back goes up one folder in the Files browser instead of closing the app.
        if (tab == 0 && !"/".equals(Vfs.norm(filesPath))) {
            filesPath = Vfs.parent(filesPath);
            refreshFiles();
            return;
        }
        if (tab != 0) {
            selectTab(0);
            return;
        }
        super.onBackPressed();
    }

    // ---------- layout ----------

    private View buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colBg());

        // Top app bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setBackgroundColor(dark ? 0xFF12191F : COL_PRIMARY);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(10), dp(14), dp(10));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("TeleDrive");
        title.setTextColor(dark ? colFg() : Color.WHITE);
        title.setTextSize(21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("Drive \u00B7 Share \u00B7 Sync");
        subtitle.setTextSize(11);
        subtitle.setTextColor(dark ? colSub() : 0xCCFFFFFF);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        headerStatus = new TextView(this);
        headerStatus.setTextSize(12);
        headerStatus.setTextColor(dark ? colAccent() : Color.WHITE);
        headerStatus.setPadding(dp(11), dp(5), dp(11), dp(5));
        headerStatus.setBackground(roundedBg(dark ? 0xFF1F2C36 : 0x33FFFFFF, 20));
        header.addView(headerStatus);
        root.addView(header);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom navigation bar
        View navLine = new View(this);
        navLine.setBackgroundColor(colDivider());
        root.addView(navLine, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(colBar());
        nav.setPadding(dp(6), dp(4), dp(6), dp(6));
        String[] names = {"Files", "Mounts", "Share", "Status", "Settings"};
        String[] icons = {"\uD83D\uDCC1", "\uD83D\uDD0C", "\uD83D\uDCE1", "\uD83D\uDCCA", "\u2699"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setPadding(dp(2), dp(4), dp(2), dp(4));
            TextView icon = new TextView(this);
            icon.setText(icons[i]);
            icon.setTextSize(18);
            icon.setGravity(Gravity.CENTER);
            icon.setPadding(dp(16), dp(2), dp(16), dp(2));
            TextView label = new TextView(this);
            label.setText(names[i]);
            label.setTextSize(11);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, dp(3), 0, 0);
            item.addView(icon);
            item.addView(label);
            item.setOnClickListener(v -> selectTab(idx));
            navIcons[i] = icon;
            navLabels[i] = label;
            nav.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(nav);
        return root;
    }

    private void selectTab(int idx) {
        tab = idx;
        for (int i = 0; i < 5; i++) {
            if (navIcons[i] == null || navLabels[i] == null) continue;
            boolean sel = i == idx;
            navIcons[i].setTextColor(sel ? colAccent() : colTabOff());
            navLabels[i].setTextColor(sel ? colAccent() : colTabOff());
            navLabels[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            if (sel) {
                GradientDrawable pill = new GradientDrawable();
                pill.setShape(GradientDrawable.RECTANGLE);
                pill.setCornerRadius(dp(12));
                pill.setColor((colAccent() & 0x00FFFFFF) | 0x1F000000);
                navIcons[i].setBackground(pill);
            } else {
                navIcons[i].setBackground(null);
            }
        }
        if (tabViews[0] == null) {
            tabViews[0] = buildFilesTab();
            tabViews[1] = buildMountsTab();
            tabViews[2] = buildShareTab();
            tabViews[3] = buildStatusTab();
            tabViews[4] = buildSettingsTab();
            for (View v : tabViews) content.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        for (int i = 0; i < 5; i++) tabViews[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        switch (idx) {
            case 0: refreshFiles(); break;
            case 1: refreshMounts(); break;
            case 2: refreshShare(); break;
            case 3: refreshStatus(); break;
            case 4: refreshSettings(); break;
        }
    }

    private void updateHeader() {
        if (headerStatus == null) return;
        if (!AppState.serviceRunning) { headerStatus.setText("\u25CF sharing off"); return; }
        String s = "";
        if (AppState.ftpRunning) s += "FTP :" + AppState.ftpPort + " ";
        if (AppState.smbRunning) s += "SMB :" + AppState.smbPort;
        headerStatus.setText("\u25CF " + (s.trim().isEmpty() ? "running" : s.trim()));
    }

    // ---------- Files tab ----------

    private View buildFilesTab() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(6));

        // Breadcrumb bar: up | path | refresh
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        Button up = iconButton("\u2191");
        up.setContentDescription("Up one folder");
        up.setOnClickListener(v -> {
            if (!"/".equals(filesPath)) { filesPath = Vfs.parent(filesPath); refreshFiles(); }
        });
        filesPathText = new TextView(this);
        filesPathText.setText("/");
        filesPathText.setTextSize(13);
        filesPathText.setTypeface(Typeface.MONOSPACE);
        filesPathText.setTextColor(colFg());
        filesPathText.setSingleLine(true);
        filesPathText.setEllipsize(TextUtils.TruncateAt.START);
        filesPathText.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable pathBg = roundedBg(colCard(), 12);
        pathBg.setStroke(dp(1), colBorder());
        filesPathText.setBackground(pathBg);
        Button refresh = iconButton("\u21BB");
        refresh.setContentDescription("Refresh folder");
        refresh.setOnClickListener(v -> {
            Config.TgAccount acc = tgAccountForPath(filesPath);
            if (acc != null) MountRegistry.invalidateTelegramIndex(acc);
            refreshFiles();
        });
        row1.addView(up);
        LinearLayout.LayoutParams pathLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pathLp.leftMargin = dp(8);
        pathLp.rightMargin = dp(8);
        row1.addView(filesPathText, pathLp);
        row1.addView(refresh);
        box.addView(row1);

        // Actions: Upload (primary) + New folder
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        Button upload = primaryButton("Upload");
        upload.setOnClickListener(v -> pickUpload());
        Button mkdir = smallButton("New folder");
        mkdir.setOnClickListener(v -> newFolderDialog());
        row2.addView(upload, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mkLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mkLp.leftMargin = dp(8);
        row2.addView(mkdir, mkLp);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(10);
        box.addView(row2, row2Lp);

        filesList = new ListView(this);
        filesList.setDivider(new ColorDrawable(colDivider()));
        filesList.setDividerHeight(1);
        filesAdapter = new FilesAdapter();
        filesList.setAdapter(filesAdapter);
        filesList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0) return;
            if (position < pendingUploads.size()) { pendingJobDialog(pendingUploads.get(position)); return; }
            int fi = position - pendingUploads.size();
            if (fi >= files.size()) return;
            Vfs.Entry e = files.get(fi);
            if (e.dir) { filesPath = Vfs.join(filesPath, e.name); refreshFiles(); }
            else fileActions(e);
        });
        filesList.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < pendingUploads.size()) { pendingJobDialog(pendingUploads.get(position)); return true; }
            int fi = position - pendingUploads.size();
            if (fi >= 0 && fi < files.size()) fileActions(files.get(fi));
            return true;
        });
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listLp.topMargin = dp(10);
        box.addView(filesList, listLp);

        filesStatus = new TextView(this);
        filesStatus.setTextSize(12);
        filesStatus.setTextColor(colSub());
        filesStatus.setPadding(dp(2), dp(8), dp(2), dp(6));
        filesStatus.setText("Ready");
        box.addView(filesStatus);
        return box;
    }

    private class FilesAdapter extends BaseAdapter {
        class Holder { TextView name; TextView info; }

        @Override public int getCount() { return pendingUploads.size() + files.size(); }
        @Override public Object getItem(int i) { return i < pendingUploads.size() ? pendingUploads.get(i) : files.get(i - pendingUploads.size()); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int i, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(8), dp(11), dp(8), dp(11));
                h = new Holder();
                h.name = new TextView(MainActivity.this);
                h.name.setTextSize(15);
                h.name.setTypeface(Typeface.DEFAULT_BOLD);
                h.name.setTextColor(colFg());
                h.name.setSingleLine(true);
                h.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                h.info = new TextView(MainActivity.this);
                h.info.setTextSize(12);
                h.info.setTextColor(colSub());
                h.info.setSingleLine(true);
                h.info.setPadding(0, dp(2), 0, 0);
                row.addView(h.name);
                row.addView(h.info);
                row.setTag(h);
                convertView = row;
            } else {
                h = (Holder) convertView.getTag();
            }
            if (i < pendingUploads.size()) {
                UploadQueue.Job j = pendingUploads.get(i);
                h.name.setTextColor(colAccent());
                h.name.setText("\u23F3  " + j.name);
                h.info.setText(pendingJobInfo(j));
                return convertView;
            }
            h.name.setTextColor(colFg());
            Vfs.Entry e = files.get(i - pendingUploads.size());
            h.name.setText((e.dir ? "\uD83D\uDCC1  " : "\uD83D\uDCC4  ") + e.name);
            if (e.dir) h.info.setText("Folder");
            else {
                String extra = formatSize(e.size);
                if (e.mtime > 0) extra += "  \u00B7  " + formatDate(e.mtime);
                h.info.setText(extra);
            }
            return convertView;
        }
    }

    /** Queued/staged uploads in the current Telegram folder (new files still uploading in the background). */
    private void loadPendingForCurrentFolder() {
        pendingUploads.clear();
        Config c = cfg != null ? cfg : AppState.cfg(this);
        if (c == null || !c.showPendingUploads) return;
        if (!isTelegramPath(filesPath)) return;
        String cur = Vfs.norm(filesPath);
        for (UploadQueue.Job j : UploadQueue.snapshot()) {
            String disp = UploadQueue.toDisplayPath(j);
            if (Vfs.parent(disp).equalsIgnoreCase(cur)) pendingUploads.add(j);
        }
    }

    private String pendingUiSig() {
        StringBuilder sb = new StringBuilder();
        for (UploadQueue.Job j : pendingUploads) sb.append(j.id).append(':').append(j.status).append(':').append(j.percent()).append(':').append(j.error).append(';');
        return sb.toString();
    }

    private void refreshPendingInFiles() {
        loadPendingForCurrentFolder();
        if (filesAdapter != null) filesAdapter.notifyDataSetChanged();
    }

    private String pendingJobInfo(UploadQueue.Job j) {
        String st;
        if ("uploading".equals(j.status)) st = "Uploading " + j.percent() + "%";
        else if ("paused".equals(j.status)) st = "Paused";
        else if ("failed".equals(j.status)) st = "Failed";
        else st = "Queued";
        String info = "New file \u00B7 " + st;
        if ("uploading".equals(j.status)) info += "  \u00B7  " + formatSize(j.done) + " / " + formatSize(j.size);
        else info += "  \u00B7  " + formatSize(j.size);
        if ("failed".equals(j.status) && j.error != null && !j.error.isEmpty()) info += "  \u00B7  " + j.error;
        return info;
    }

    private void pendingJobDialog(final UploadQueue.Job j) {
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(j.name)
                .setMessage(pendingJobInfo(j) + "\n\u2192 " + UploadQueue.toDisplayPath(j))
                .setNegativeButton("Close", null);
        if ("failed".equals(j.status)) {
            b.setPositiveButton("Retry", (d, w) -> {
                UploadQueue.retryFailed();
                refreshPendingInFiles();
                refreshUploads();
                toast("Retrying failed uploads");
            });
        } else {
            b.setPositiveButton("Cancel upload", (d, w) -> {
                UploadQueue.removeJob(j.id);
                refreshPendingInFiles();
                refreshUploads();
                toast("Upload cancelled");
            });
        }
        b.show();
    }

    private VfsRouter buildBrowseRouter() {
        cfg = AppState.cfg(this);
        File lr = MountRegistry.localRoot(this);
        VfsRouter r = new VfsRouter(lr == null ? null : new LocalVfs(lr));
        Set<String> usedTg = new HashSet<>();
        for (Config.TgAccount a : cfg.tgAccounts) {
            Vfs tg = MountRegistry.telegram(this, a);
            if (tg == null) continue;
            String name = Config.folderNameOf(a);
            String base = name;
            int i = 2;
            while (!usedTg.add(name.toLowerCase(Locale.ROOT))) name = base + " (" + (i++) + ")";
            r.addTelegram(name, tg);
        }
        Set<String> used = new HashSet<>();
        for (Config.Profile p : cfg.profiles) {
            if (!p.mount) continue;
            r.addMount(MountRegistry.mountName(p, used), MountRegistry.get(p));
        }
        return r;
    }

    /** The Telegram account whose home-page folder contains this path, or null. */
    private Config.TgAccount tgAccountForPath(String path) {
        String n = Vfs.norm(path);
        if (n.equals("/")) return null;
        String first = n.substring(1).split("/")[0];
        if (first.equalsIgnoreCase("Local") || first.equalsIgnoreCase("Mounts")) return null;
        return AppState.cfg(this).tgAccountByFolder(first);
    }

    private void refreshFiles() {
        ActivityGate.folderUsed();
        loadPendingForCurrentFolder();
        final String path = filesPath;
        filesPathText.setText(path);
        filesStatus.setText("Loading " + path + " ...");
        exec.execute(() -> {
            try {
                VfsRouter r = buildBrowseRouter();
                filesRouter = r;
                List<Vfs.Entry> list = r.list(path);
                Collections.sort(list, new Comparator<Vfs.Entry>() {
                    @Override public int compare(Vfs.Entry a, Vfs.Entry b) {
                        if (a.dir != b.dir) return a.dir ? -1 : 1;
                        return a.name.compareToIgnoreCase(b.name);
                    }
                });
                final List<Vfs.Entry> done = list;
                runOnUiThread(() -> {
                    if (!path.equals(filesPath)) return;
                    files.clear();
                    files.addAll(done);
                    filesAdapter.notifyDataSetChanged();
                    filesStatus.setText(path + "  -  " + done.size() + " item(s)");
                });
            } catch (Exception e) {
                final String m = msg(e);
                runOnUiThread(() -> {
                    filesStatus.setText("Error: " + m);
                    toast("Error: " + m);
                });
            }
        });
    }

    private void fileActions(final Vfs.Entry e) {
        final String full = Vfs.join(filesPath, e.name);
        String[] options = e.dir ? new String[]{"Rename", "Delete"} : new String[]{"Open / Play", "Download", "Rename", "Delete"};
        new AlertDialog.Builder(this).setTitle(e.name).setItems(options, (d, which) -> {
            if (e.dir) {
                if (which == 0) renameDialog(full, e.name, true);
                else deleteConfirm(full, e.name, true);
            } else {
                switch (which) {
                    case 0: openPlay(full, e.name); break;
                    case 1: requestDownload(full, e.name, e.size); break;
                    case 2: renameDialog(full, e.name, false); break;
                    case 3: deleteConfirm(full, e.name, false); break;
                }
            }
        }).setNegativeButton("Close", null).show();
    }

    private void openPlay(final String fullPath, final String name) {
        ActivityGate.folderUsed();
        filesStatus.setText("Opening " + name + " ...");
        exec.execute(() -> {
            try {
                int port = streamServer.start();
                String url = "http://127.0.0.1:" + port + "/stream?path=" + URLEncoder.encode(fullPath, "UTF-8");
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(Uri.parse(url), StreamServer.mimeFor(name));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        startActivity(i);
                        filesStatus.setText("Opened " + name);
                    } catch (ActivityNotFoundException ex) {
                        toast("No app can open this file");
                    }
                });
            } catch (Exception ex) {
                final String m = msg(ex);
                runOnUiThread(() -> { toast("Open failed: " + m); filesStatus.setText("Open failed: " + m); });
            }
        });
    }

    private void requestDownload(String fullPath, String name, long size) {
        pendingDownloadPath = fullPath;
        pendingDownloadName = name;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_TITLE, name);
        try { startActivityForResult(i, REQ_SAVE); }
        catch (ActivityNotFoundException ex) { toast("No file picker available"); }
    }

    private void startDownload(final Uri uri) {
        final String path = pendingDownloadPath;
        final String name = pendingDownloadName;
        pendingDownloadPath = null;
        pendingDownloadName = null;
        if (path == null) return;
        showProgress("Downloading " + name, true);
        exec.execute(() -> {
            try {
                VfsRouter r = filesRouter;
                if (r == null) { r = buildBrowseRouter(); filesRouter = r; }
                OutputStream os = getContentResolver().openOutputStream(uri, "w");
                if (os == null) throw new java.io.IOException("Cannot write to the destination");
                byte[] buf = new byte[64 * 1024];
                int n;
                long done = 0;
                try (ActivityGate.Lease lease = ActivityGate.beginRead()) {
                    InputStream in = r.openRead(path, 0);
                    try {
                        while ((n = in.read(buf)) > 0) {
                            if (progressCancelled) throw new java.io.IOException("Cancelled");
                            lease.touch();
                            os.write(buf, 0, n);
                            done += n;
                            updateProgress(done, -1);
                        }
                    } finally {
                        in.close();
                    }
                }
                os.flush();
                os.close();
                hideProgress();
                final String doneName = name;
                runOnUiThread(() -> { toast("Saved " + doneName); filesStatus.setText("Saved " + doneName); });
            } catch (Exception ex) {
                hideProgress();
                final String m = msg(ex);
                runOnUiThread(() -> {
                    if ("Cancelled".equals(m)) filesStatus.setText("Download cancelled");
                    else { toast("Download failed: " + m); filesStatus.setText("Download failed: " + m); }
                });
            }
        });
    }

    private void pickUpload() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_OPEN_DOC); }
        catch (ActivityNotFoundException ex) { toast("No file picker available"); }
    }

    private void startUpload(final Uri uri) {
        String name = "upload.bin";
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni);
            }
        } catch (Exception ignored) {
        } finally {
            try { if (c != null) c.close(); } catch (Exception ignored) { }
        }
        final String fileName = name;
        final String dest = Vfs.join(filesPath, fileName);
        if (isTelegramPath(filesPath)) {
            // Telegram drive: stage the content in the local temporary folder and upload it in the
            // background (resumable, pausable) through UploadQueue.
            filesStatus.setText("Staging " + fileName + " ...");
            exec.execute(() -> {
                try {
                    UploadQueue.stageFromUri(this, dest, uri);
                    if (!AppState.serviceRunning) TeleDriveService.start(this);
                    runOnUiThread(() -> {
                        refreshPendingInFiles();
                        toast("Staged " + fileName + " — uploading in background");
                        filesStatus.setText("Staged " + fileName + " in the upload queue (Settings > Transfers)");
                    });
                } catch (Exception ex) {
                    fail("Could not stage file", ex);
                }
            });
            return;
        }
        showProgress("Uploading " + fileName, false);

        exec.execute(() -> {
            try {
                InputStream is = getContentResolver().openInputStream(uri);
                if (is == null) throw new java.io.IOException("Cannot open the selected file");
                File tmp = File.createTempFile("up-", ".tmp", getCacheDir());
                try (OutputStream os = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long done = 0;
                    while ((n = is.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        done += n;
                        updateProgress(done, -1);
                    }
                }
                is.close();
                VfsRouter r = filesRouter;
                if (r == null) { r = buildBrowseRouter(); filesRouter = r; }
                Toast.makeText(this, "Uploading " + fileName + " ...", Toast.LENGTH_SHORT).show();
                r.put(dest, tmp);
                tmp.delete();
                hideProgress();
                runOnUiThread(() -> { toast("Uploaded " + fileName); refreshFiles(); });
            } catch (Exception ex) {
                hideProgress();
                final String m = msg(ex);
                runOnUiThread(() -> { toast("Upload failed: " + m); filesStatus.setText("Upload failed: " + m); });
            }
        });
    }

    private boolean isTelegramPath(String path) {
        Config.TgAccount a = tgAccountForPath(path);
        return a != null && MountRegistry.telegram(this, a) != null;
    }

    private void newFolderDialog() {
        final EditText input = new EditText(this);
        input.setHint("Folder name");
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this).setTitle("New folder").setView(box)
                .setPositiveButton("Create", (d, w) -> {
                    final String name = input.getText().toString().trim();
                    if (!validName(name)) return;
                    final String dest = Vfs.join(filesPath, name);
                    exec.execute(() -> {
                        try {
                            VfsRouter r = filesRouter;
                            if (r == null) { r = buildBrowseRouter(); filesRouter = r; }
                            r.mkdir(dest);
                            runOnUiThread(() -> { toast("Created " + name); refreshFiles(); });
                        } catch (Exception ex) { fail("Could not create folder", ex); }
                    });
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void renameDialog(final String fullPath, final String oldName, final boolean dir) {
        final EditText input = new EditText(this);
        input.setText(oldName);
        input.setSelection(input.getText().length());
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this).setTitle("Rename").setView(box)
                .setPositiveButton("Rename", (d, w) -> {
                    final String name = input.getText().toString().trim();
                    if (!validName(name) || name.equals(oldName)) return;
                    final String dest = Vfs.join(Vfs.parent(fullPath), name);
                    exec.execute(() -> {
                        try {
                            VfsRouter r = filesRouter;
                            if (r == null) { r = buildBrowseRouter(); filesRouter = r; }
                            r.rename(fullPath, dest);
                            runOnUiThread(() -> { toast("Renamed to " + name); refreshFiles(); });
                        } catch (Exception ex) { fail("Rename failed", ex); }
                    });
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void deleteConfirm(final String fullPath, final String name, final boolean dir) {
        new AlertDialog.Builder(this)
                .setTitle("Delete " + (dir ? "folder" : "file") + "?")
                .setMessage(name + (dir ? "\n\nEverything inside this folder will be deleted." : ""))
                .setPositiveButton("Delete", (d, w) -> exec.execute(() -> {
                    try {
                        VfsRouter r = filesRouter;
                        if (r == null) { r = buildBrowseRouter(); filesRouter = r; }
                        r.delete(fullPath);
                        runOnUiThread(() -> { toast("Deleted " + name); refreshFiles(); });
                    } catch (Exception ex) { fail("Delete failed", ex); }
                }))
                .setNegativeButton("Cancel", null).show();
    }

    // ---------- Mounts tab ----------

    private View buildMountsTab() {
        ScrollView sc = new ScrollView(this);
        mountsBox = new LinearLayout(this);
        mountsBox.setOrientation(LinearLayout.VERTICAL);
        mountsBox.setPadding(dp(14), dp(10), dp(14), dp(24));
        sc.addView(mountsBox);
        return sc;
    }

    private void refreshMounts() {
        cfg = AppState.cfg(this);
        mountsBox.removeAllViews();

        // Quick actions: add / scan / import
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button add = primaryButton("Add profile");
        add.setOnClickListener(v -> editProfileDialog(null));
        Button scan = smallButton("Scan QR");
        scan.setOnClickListener(v -> scanQr());
        Button paste = smallButton("Import QR text");
        paste.setOnClickListener(v -> importQrTextDialog());
        actions.addView(add, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sLp.leftMargin = dp(8);
        actions.addView(scan, sLp);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pLp.leftMargin = dp(8);
        actions.addView(paste, pLp);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.bottomMargin = dp(10);
        mountsBox.addView(actions, actLp);

        mountsBox.addView(note("Mounted drives are exposed to Android's system file picker / Files app under TeleDrive and shared on the LAN in the /Mounts folder. Protocols: FTP and SMB (SMB2/3)."));

        // Telegram drives: one external-drive card per linked account, using its home-page folder name.
        boolean anyTg = false;
        for (final Config.TgAccount acc : new ArrayList<>(cfg.tgAccounts)) {
            if (MountRegistry.telegram(this, acc) == null) continue;
            anyTg = true;
            final String folder = Config.folderNameOf(acc);
            LinearLayout tgCard = newHighlightCard();
            LinearLayout tgHead = new LinearLayout(this);
            tgHead.setOrientation(LinearLayout.HORIZONTAL);
            tgHead.setGravity(Gravity.CENTER_VERTICAL);
            TextView tgTitle = new TextView(this);
            tgTitle.setText(folder);
            tgTitle.setTextSize(15);
            tgTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tgTitle.setTextColor(colFg());
            tgHead.addView(tgTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView tgBadge = new TextView(this);
            tgBadge.setText("EXTERNAL DRIVE");
            tgBadge.setTextSize(10);
            tgBadge.setTypeface(Typeface.DEFAULT_BOLD);
            tgBadge.setTextColor(colAccent());
            tgBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
            tgBadge.setBackground(roundedBg((colAccent() & 0x00FFFFFF) | 0x22000000, 20));
            tgHead.addView(tgBadge);
            tgCard.addView(tgHead);
            TextView tgSub = new TextView(this);
            tgSub.setText("Account: " + acc.label()
                    + "\nMounted like an external/USB drive: it appears in the system Files app and other file managers as the storage \"" + folder + "\" with full read/write (copy in/out, rename, delete). It is also shared over FTP and SMB as folder /" + folder + ".");
            tgSub.setTextSize(12);
            tgSub.setTextColor(colSub());
            tgSub.setPadding(0, dp(4), 0, dp(8));
            tgCard.addView(tgSub);
            LinearLayout tgBtns = new LinearLayout(this);
            tgBtns.setOrientation(LinearLayout.HORIZONTAL);
            Button tgOpenFiles = smallButton("Open in file manager");
            tgOpenFiles.setOnClickListener(v -> openTelegramInFileManager("tg:" + acc.id));
            Button tgOpenApp = smallButton("Open in TeleDrive");
            tgOpenApp.setOnClickListener(v -> { filesPath = "/" + folder; selectTab(0); });
            tgBtns.addView(tgOpenFiles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tLp.leftMargin = dp(8);
            tgBtns.addView(tgOpenApp, tLp);
            tgCard.addView(tgBtns);
            addCard(mountsBox, tgCard);
        }
        if (!anyTg) {
            LinearLayout tgMissing = newCard();
            tgMissing.addView(note("No Telegram account is linked. Add one in Settings > Telegram accounts (folder name, api_id, api_hash and QR login) to mount it as an external drive and share it as a home-page folder."));
            addCard(mountsBox, tgMissing);
        }

        // System file picker entry
        LinearLayout sysCard = newCard();
        sysCard.addView(cardTitle("System file picker"));
        sysCard.addView(note("Open TeleDrive's roots (Local, Telegram, mounted profiles) inside Android's own file picker and Files app."));
        Button openSys = smallButton("Open in system file picker");
        openSys.setOnClickListener(v -> openSystemPicker());
        sysCard.addView(openSys);
        addCard(mountsBox, sysCard);

        mountsBox.addView(section("Remote profiles"));
        if (cfg.profiles.isEmpty()) {
            LinearLayout empty = newCard();
            empty.addView(note("No remote drives yet. Tap \"Add profile\" for FTP/SMB, or import a TeleDrive QR code."));
            addCard(mountsBox, empty);
        }
        for (final Config.Profile p : new ArrayList<>(cfg.profiles)) {
            LinearLayout card = newCard();
            TextView title = new TextView(this);
            title.setText(p.name);
            title.setTextSize(15);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(colFg());
            card.addView(title);
            TextView sub = new TextView(this);
            sub.setText(p.summary() + "\nuser: " + p.user);
            sub.setTextSize(12);
            sub.setTextColor(colSub());
            sub.setPadding(0, dp(3), 0, dp(4));
            card.addView(sub);
            TextView proto = new TextView(this);
            proto.setText(("smb".equalsIgnoreCase(p.protocol) ? "SMB" : "FTP"));
            proto.setTextSize(10);
            proto.setTypeface(Typeface.DEFAULT_BOLD);
            proto.setTextColor(colAccent());
            card.addView(proto);
            toggleRow(card, "Mounted in system files", "Shared in /Mounts and visible in the Files app", p.mount, (b, checked) -> {
                p.mount = checked;
                AppState.save(MainActivity.this);
                MountRegistry.invalidate(p.id);
                notifyRoots();
                restartServiceIfRunning();
            });
            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            Button edit = smallButton("Edit");
            edit.setOnClickListener(v -> editProfileDialog(p));
            Button del = dangerButton("Delete");
            del.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Delete profile?").setMessage(p.name + " (" + p.host + ")")
                    .setPositiveButton("Delete", (d, w) -> {
                        cfg.profiles.remove(p);
                        AppState.save(this);
                        MountRegistry.invalidate(p.id);
                        notifyRoots();
                        restartServiceIfRunning();
                        refreshMounts();
                    }).setNegativeButton("Cancel", null).show());
            btns.addView(edit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dLp.leftMargin = dp(8);
            btns.addView(del, dLp);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bLp.topMargin = dp(4);
            card.addView(btns, bLp);
            addCard(mountsBox, card);
        }
    }

    private void openSystemPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            Config.TgAccount firstTg = null;
            for (Config.TgAccount a : cfg.tgAccounts) {
                if (MountRegistry.telegram(this, a) != null) { firstTg = a; break; }
            }
            if (firstTg != null) {
                i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildRootUri(TeleDriveProvider.AUTHORITY, "tg:" + firstTg.id));
            } else {
                for (Config.Profile p : cfg.profiles) {
                    if (p.mount) {
                        i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildRootUri(TeleDriveProvider.AUTHORITY, p.id));
                        break;
                    }
                }
            }
            startActivity(i);
        } catch (Exception e) {
            toast("System file picker unavailable: " + msg(e));
        }
    }

    /** Opens the system Files app (picker) directly on a Telegram account drive root, like an external drive. */
    private void openTelegramInFileManager(String rootId) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildRootUri(TeleDriveProvider.AUTHORITY, rootId));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            toast("System file picker unavailable: " + msg(e));
        }
    }

    private void editProfileDialog(final Config.Profile existing) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final Spinner proto = new Spinner(this);
        ArrayAdapter<String> pa = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new String[]{"FTP", "SMB"});
        pa.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        proto.setAdapter(pa);
        final EditText name = edit(existing == null ? "" : existing.name, "Name (e.g. Home PC)");
        final EditText host = edit(existing == null ? "" : existing.host, "Host / IP");
        final EditText port = edit(existing == null ? "" : String.valueOf(existing.port), "Port");
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText user = edit(existing == null ? "" : existing.user, "Username");
        final EditText pass = edit(existing == null ? "" : existing.pass, "Password");
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText domain = edit(existing == null ? "" : existing.domain, "SMB domain (optional)");
        final EditText root = edit(existing == null ? "/" : existing.root, "FTP folder (/) or SMB share (Mounts)");
        final CheckBox mount = new CheckBox(this);
        mount.setText("Mount in system files & share in /Mounts");
        mount.setChecked(existing == null || existing.mount);
        styleCheckBox(mount);
        if (existing != null) proto.setSelection("smb".equalsIgnoreCase(existing.protocol) ? 1 : 0);

        box.addView(label("Protocol"));
        box.addView(proto);
        box.addView(label("Name"));
        box.addView(name);
        box.addView(label("Host / IP"));
        box.addView(host);
        box.addView(label("Port"));
        box.addView(port);
        box.addView(label("Username"));
        box.addView(user);
        box.addView(label("Password"));
        box.addView(pass);
        box.addView(label("SMB domain (optional)"));
        box.addView(domain);
        box.addView(label("Remote folder (FTP) / share[/path] (SMB)"));
        box.addView(root);
        box.addView(mount);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);

        new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add profile" : "Edit profile")
                .setView(sc)
                .setPositiveButton("Save", (d, w) -> {
                    String h = host.getText().toString().trim();
                    if (h.isEmpty()) { toast("Host is required"); return; }
                    boolean smb = proto.getSelectedItemPosition() == 1;
                    Config.Profile p = existing == null ? new Config.Profile() : existing;
                    p.protocol = smb ? "smb" : "ftp";
                    p.name = name.getText().toString().trim().isEmpty() ? h : name.getText().toString().trim();
                    p.host = h;
                    int defPort = smb ? 445 : 2121;
                    try { p.port = Integer.parseInt(port.getText().toString().trim()); } catch (Exception e) { p.port = defPort; }
                    if (p.port <= 0 || p.port > 65535) p.port = defPort;
                    p.user = user.getText().toString().trim();
                    p.pass = pass.getText().toString();
                    p.domain = domain.getText().toString().trim();
                    String r = root.getText().toString().trim();
                    if (r.isEmpty()) r = smb ? "Mounts" : "/";
                    p.root = r;
                    p.mount = mount.isChecked();
                    if (existing == null) cfg.profiles.add(p);
                    AppState.save(this);
                    MountRegistry.invalidate(p.id);
                    notifyRoots();
                    restartServiceIfRunning();
                    refreshMounts();
                    toast("Profile saved");
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void scanQr() {
        try { startActivityForResult(new Intent(this, QrScannerActivity.class), REQ_QR); }
        catch (Exception e) { toast("Cannot open scanner: " + msg(e)); }
    }

    private void importQrTextDialog() {
        final EditText input = new EditText(this);
        input.setHint("Paste TeleDrive QR payload (JSON or ftp:// / smb:// link)");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this).setTitle("Import QR text").setView(box)
                .setPositiveButton("Import", (d, w) -> handleQrText(input.getText().toString()))
                .setNegativeButton("Cancel", null).show();
    }

    private void handleQrText(String text) {
        QrPayload.Data d = QrPayload.parse(text);
        if (d == null) {
            toast("Not a TeleDrive QR payload");
            return;
        }
        cfg = AppState.cfg(this);
        String msg = QrPayload.apply(cfg, d);
        if (msg == null) { toast("Could not import this QR code"); return; }
        AppState.save(this);
        MountRegistry.clear();
        notifyRoots();
        restartServiceIfRunning();
        if (tab == 1) refreshMounts();
        if (tab == 4) refreshSettings();
        toast(msg);
        new AlertDialog.Builder(this).setTitle("QR login").setMessage(msg + "\n\nProfile saved and mounted. API keys (if present) were stored encrypted.")
                .setPositiveButton("OK", null).show();
    }

    // ---------- Share tab ----------

    private View buildShareTab() {
        ScrollView sc = new ScrollView(this);
        shareBox = new LinearLayout(this);
        shareBox.setOrientation(LinearLayout.VERTICAL);
        shareBox.setPadding(dp(14), dp(10), dp(14), dp(24));
        sc.addView(shareBox);
        return sc;
    }

    private void refreshShare() {
        cfg = AppState.cfg(this);
        shareBox.removeAllViews();

        // ---- Sharing service ----
        LinearLayout svcCard = newCard();
        shareServiceText = new TextView(this);
        shareServiceText.setTextSize(15);
        shareServiceText.setTypeface(Typeface.DEFAULT_BOLD);
        shareServiceText.setTextColor(colFg());
        svcCard.addView(shareServiceText);
        LinearLayout svcRow = new LinearLayout(this);
        svcRow.setOrientation(LinearLayout.HORIZONTAL);
        Button start = primaryButton("Start");
        start.setOnClickListener(v -> { TeleDriveService.start(this); handler.postDelayed(() -> { updateShareStatusTexts(); refreshShare(); }, 700); });
        Button stop = dangerButton("Stop");
        stop.setOnClickListener(v -> { TeleDriveService.stop(this); handler.postDelayed(() -> { updateShareStatusTexts(); refreshShare(); }, 400); });
        Button restart = smallButton("Restart");
        restart.setOnClickListener(v -> { applyShare(null, true); });
        svcRow.addView(start, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sLp.leftMargin = dp(8);
        svcRow.addView(stop, sLp);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.leftMargin = dp(8);
        svcRow.addView(restart, rLp);
        LinearLayout.LayoutParams svcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svcLp.topMargin = dp(10);
        svcCard.addView(svcRow, svcLp);
        addCard(shareBox, svcCard);

        // ---- Servers ----
        LinearLayout serversCard = newCard();
        serversCard.addView(cardTitle("Servers"));
        final Switch ftpOn = toggleRow(serversCard, "FTP server", "Shared on Wi-Fi / LAN", cfg.ftpEnabled, null);
        LinearLayout ftpRow = new LinearLayout(this);
        ftpRow.setOrientation(LinearLayout.HORIZONTAL);
        ftpRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView pl = new TextView(this);
        pl.setText("Port");
        pl.setTextSize(12);
        pl.setTextColor(colLabel());
        final EditText ftpPort = edit(String.valueOf(cfg.ftpPort), "2121");
        shareFtpPort = ftpPort;
        ftpPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        ftpRow.addView(pl);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        plp.leftMargin = dp(10);
        ftpRow.addView(ftpPort, plp);
        serversCard.addView(ftpRow);
        shareFtpStatus = new TextView(this);
        shareFtpStatus.setTextSize(12);
        shareFtpStatus.setTextColor(colNote());
        shareFtpStatus.setPadding(0, dp(6), 0, dp(2));
        serversCard.addView(shareFtpStatus);

        View div1 = new View(this);
        div1.setBackgroundColor(colDivider());
        LinearLayout.LayoutParams d1lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        d1lp.topMargin = dp(8);
        d1lp.bottomMargin = dp(2);
        serversCard.addView(div1, d1lp);

        final Switch smbOn = toggleRow(serversCard, "SMB server", "SMB 2.1, shared on Wi-Fi / LAN", cfg.smbEnabled, null);
        LinearLayout smbRow = new LinearLayout(this);
        smbRow.setOrientation(LinearLayout.HORIZONTAL);
        smbRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView sl = new TextView(this);
        sl.setText("Port");
        sl.setTextSize(12);
        sl.setTextColor(colLabel());
        final EditText smbPort = edit(String.valueOf(cfg.smbPort), "445");
        shareSmbPort = smbPort;
        smbPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        smbRow.addView(sl);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(10);
        smbRow.addView(smbPort, slp);
        serversCard.addView(smbRow);
        shareSmbStatus = new TextView(this);
        shareSmbStatus.setTextSize(12);
        shareSmbStatus.setTextColor(colNote());
        shareSmbStatus.setPadding(0, dp(6), 0, dp(2));
        serversCard.addView(shareSmbStatus);

        View div3 = new View(this);
        div3.setBackgroundColor(colDivider());
        LinearLayout.LayoutParams d3lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        d3lp.topMargin = dp(8);
        d3lp.bottomMargin = dp(2);
        serversCard.addView(div3, d3lp);

        final Switch s3On = toggleRow(serversCard, "S3 server", "S3-compatible storage on the Telegram drive", cfg.s3Enabled, null);
        LinearLayout s3PortRow = new LinearLayout(this);
        s3PortRow.setOrientation(LinearLayout.HORIZONTAL);
        s3PortRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView s3pl = new TextView(this);
        s3pl.setText("Port");
        s3pl.setTextSize(12);
        s3pl.setTextColor(colLabel());
        final EditText s3PortE = edit(String.valueOf(cfg.s3Port), "9000");
        shareS3Port = s3PortE;
        s3PortE.setInputType(InputType.TYPE_CLASS_NUMBER);
        s3PortRow.addView(s3pl);
        LinearLayout.LayoutParams s3plp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        s3plp.leftMargin = dp(10);
        s3PortRow.addView(s3PortE, s3plp);
        serversCard.addView(s3PortRow);

        LinearLayout s3AkRow = new LinearLayout(this);
        s3AkRow.setOrientation(LinearLayout.HORIZONTAL);
        s3AkRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView s3akl = new TextView(this);
        s3akl.setText("Access key");
        s3akl.setTextSize(12);
        s3akl.setTextColor(colLabel());
        final EditText s3AkE = edit(cfg.s3AccessKey, "access key");
        s3AkE.setSingleLine(true);
        s3AkRow.addView(s3akl);
        LinearLayout.LayoutParams s3aklp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        s3aklp.leftMargin = dp(10);
        s3AkRow.addView(s3AkE, s3aklp);
        serversCard.addView(s3AkRow);

        LinearLayout s3SkRow = new LinearLayout(this);
        s3SkRow.setOrientation(LinearLayout.HORIZONTAL);
        s3SkRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView s3skl = new TextView(this);
        s3skl.setText("Secret key");
        s3skl.setTextSize(12);
        s3skl.setTextColor(colLabel());
        final EditText s3SkE = edit(cfg.s3SecretKey, "secret key");
        s3SkE.setSingleLine(true);
        s3SkRow.addView(s3skl);
        LinearLayout.LayoutParams s3sklp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        s3sklp.leftMargin = dp(10);
        s3SkRow.addView(s3SkE, s3sklp);
        serversCard.addView(s3SkRow);

        shareS3Status = new TextView(this);
        shareS3Status.setTextSize(12);
        shareS3Status.setTextColor(colNote());
        shareS3Status.setPadding(0, dp(6), 0, dp(2));
        serversCard.addView(shareS3Status);

        // ---- Shared folders ----
        LinearLayout sharedCard = newCard();
        sharedCard.addView(cardTitle("Shared folders"));

        final Switch localOn = toggleRow(sharedCard, "Local phone storage", "Share this phone's local system drive", cfg.shareLocal, null);
        shareLocalPath = new TextView(this);
        shareLocalPath.setTextSize(12);
        shareLocalPath.setTextColor(colNote());
        shareLocalPath.setPadding(0, 0, 0, dp(6));
        sharedCard.addView(shareLocalPath);
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Button grant = smallButton("Grant all-files access");
            grant.setOnClickListener(v -> requestAllFiles());
            sharedCard.addView(grant);
        } else if (Build.VERSION.SDK_INT < 30 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            Button grant = smallButton("Grant storage permission");
            grant.setOnClickListener(v -> requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM));
            sharedCard.addView(grant);
        }

        View div2 = new View(this);
        div2.setBackgroundColor(colDivider());
        LinearLayout.LayoutParams d2lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        d2lp.topMargin = dp(2);
        d2lp.bottomMargin = dp(2);
        sharedCard.addView(div2, d2lp);

        final Switch mountsOn = toggleRow(sharedCard, "Mounted remote drives", "Folder /Mounts", cfg.shareMounts, null);
        final Switch telegramOn = toggleRow(sharedCard, "Telegram drive", "Folder /Telegram", cfg.shareTelegram, null);

        // Apply button lives in the Servers card (it persists toggles + ports and restarts sharing).
        Button apply = primaryButton("Apply & restart sharing");
        apply.setOnClickListener(v -> applyShare(new Object[]{ftpOn, ftpPort, smbOn, smbPort, localOn, mountsOn, telegramOn, s3On, s3PortE, s3AkE, s3SkE}, true));
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        apLp.topMargin = dp(12);
        serversCard.addView(apply, apLp);

        addCard(shareBox, serversCard);
        addCard(shareBox, sharedCard);

        // ---- Accounts & permissions ----
        shareBox.addView(section("Accounts & permissions"));
        shareBox.addView(note("FTP and SMB login accounts. Read-only accounts can browse/download only. Scope decides whether the account sees the phone's local drive and/or the mounted remote drives."));
        for (final ShareUser u : new ArrayList<>(cfg.users)) {
            LinearLayout card = newCard();
            TextView info = new TextView(this);
            info.setText(u.username);
            info.setTextSize(15);
            info.setTypeface(Typeface.DEFAULT_BOLD);
            info.setTextColor(colFg());
            card.addView(info);
            TextView access = new TextView(this);
            access.setText((u.readOnly ? "Read-only \u00B7 view & download" : "Read/write \u00B7 full access")
                    + "\nLocal: " + (u.allowLocal ? "yes" : "no")
                    + "   \u00B7   Mounted: " + (u.allowMounts ? "yes" : "no")
                    + "   \u00B7   Telegram: " + (u.allowTelegram ? "yes" : "no"));
            access.setTextSize(12);
            access.setTextColor(colSub());
            access.setPadding(0, dp(3), 0, dp(4));
            card.addView(access);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button edit = smallButton("Edit");
            edit.setOnClickListener(v -> userEditDialog(u));
            Button del = dangerButton("Delete");
            del.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Delete account?").setMessage(u.username)
                    .setPositiveButton("Delete", (d, w) -> {
                        cfg.users.remove(u);
                        AppState.save(this);
                        restartServiceIfRunning();
                        refreshShare();
                    }).setNegativeButton("Cancel", null).show());
            row.addView(edit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dlp.leftMargin = dp(8);
            row.addView(del, dlp);
            card.addView(row);
            addCard(shareBox, card);
        }
        LinearLayout userButtons = new LinearLayout(this);
        userButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button addUser = primaryButton("Add account");
        addUser.setOnClickListener(v -> userEditDialog(null));
        Button qrBtn = smallButton("Login QR");
        qrBtn.setOnClickListener(v -> pickUserForQr());
        userButtons.addView(addUser, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        qlp.leftMargin = dp(8);
        userButtons.addView(qrBtn, qlp);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.bottomMargin = dp(4);
        shareBox.addView(userButtons, ulp);

        // ---- Connect from a PC / another phone ----
        shareBox.addView(section("Connect from Windows / Android"));
        LinearLayout connCard = newCard();
        TextView how = new TextView(this);
        how.setTextSize(12);
        how.setTextColor(colLabel());
        how.setLineSpacing(dp(2), 1f);
        how.setText(connectHintText());
        connCard.addView(how);
        Button showInfo = smallButton("Show connection details (asks password)");
        showInfo.setOnClickListener(v -> pickAccountForConnectInfo());
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shlp.topMargin = dp(10);
        connCard.addView(showInfo, shlp);
        addCard(shareBox, connCard);

        updateShareStatusTexts();
    }

    private String connectHintText() {
        String ip = lanIp();
        int fp = AppState.ftpRunning ? AppState.ftpPort : cfg.ftpPort;
        int sp = AppState.smbRunning ? AppState.smbPort : cfg.smbPort;
        StringBuilder sb = new StringBuilder();
        sb.append("This device IP: ").append(ip).append('\n');
        if (cfg.ftpEnabled) sb.append("FTP: ftp://").append(ip).append(':').append(fp).append("/   (port ").append(fp).append(")\n");
        if (cfg.smbEnabled) {
            StringBuilder shares = new StringBuilder("TeleDrive, Local");
            for (Config.TgAccount a : cfg.tgAccounts) {
                if (MountRegistry.telegram(this, a) != null) shares.append(", ").append(Config.folderNameOf(a));
            }
            shares.append(", Mounts");
            sb.append("SMB: \\\\").append(ip).append("\\TeleDrive   (port ").append(sp).append("; shares: ").append(shares).append(")\n");
        }
        if (cfg.s3Enabled) {
            int s3p = AppState.s3Running ? AppState.s3Port : cfg.s3Port;
            sb.append("S3: http://").append(ip).append(':').append(s3p)
                    .append("   (path-style, region us-east-1, access key ").append(cfg.s3AccessKey)
                    .append(", secret key ").append(cfg.s3SecretKey).append(")\n");
        }
        sb.append("Accounts: ");
        if (cfg.users.isEmpty()) sb.append("(none — add one above)");
        else for (int i = 0; i < cfg.users.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(cfg.users.get(i).username);
        }
        sb.append('\n');
        sb.append("\nWindows: File Explorer address bar → type the ftp:// address above. For SMB use Map network drive (or Run) → \\\\")
                .append(ip).append("\\TeleDrive and log in with the account and its password.\n");
        sb.append("Android: in any file manager with FTP/SMB support (MiXplorer, CX File Explorer, FX, ES…) add a new FTP or SMB connection with host ")
                .append(ip).append(", port ").append(fp).append(" (FTP) or ").append(sp).append(" (SMB), the username and its password.");
        StringBuilder tgFolders = new StringBuilder();
        for (Config.TgAccount a : cfg.tgAccounts) {
            if (MountRegistry.telegram(this, a) != null) {
                if (tgFolders.length() > 0) tgFolders.append(", ");
                tgFolders.append("/").append(Config.folderNameOf(a));
            }
        }
        if (tgFolders.length() > 0) sb.append(" The Telegram drives are also folders (").append(tgFolders).append(") there.");
        sb.append('\n');
        sb.append("Telegram drives as external drives on Android: Mounts tab → \"Open in file manager\" (or any file manager → \"Storage\" → the account folder name).\n");
        sb.append("Passwords are stored only as hashes, so tap the button below and enter the password to see the full addresses including the password.");
        return sb.toString();
    }

    private void pickAccountForConnectInfo() {
        cfg = AppState.cfg(this);
        if (cfg.users.isEmpty()) { toast("Add an account first"); return; }
        if (cfg.users.size() == 1) { promptPasswordForConnectInfo(cfg.users.get(0).username); return; }
        final String[] names = new String[cfg.users.size()];
        for (int i = 0; i < names.length; i++) names[i] = cfg.users.get(i).username;
        new AlertDialog.Builder(this).setTitle("Account").setItems(names, (d, which) -> promptPasswordForConnectInfo(names[which])).show();
    }

    private void promptPasswordForConnectInfo(final String username) {
        final EditText pw = edit("", "Password of " + username);
        pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(pw);
        new AlertDialog.Builder(this).setTitle("Connection details").setView(box)
                .setPositiveButton("Show", (d, w) -> {
                    String p = pw.getText().toString();
                    cfg = AppState.cfg(this);
                    ShareUser u = cfg.userByName(username);
                    if (u == null) { toast("Account not found"); return; }
                    if (!u.verifyPassword(p)) { toast("Wrong password for " + username); return; }
                    showConnectInfoDialog(u, p);
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void showConnectInfoDialog(ShareUser u, String pw) {
        cfg = AppState.cfg(this);
        String ip = lanIp();
        int fp = AppState.ftpRunning ? AppState.ftpPort : cfg.ftpPort;
        int sp = AppState.smbRunning ? AppState.smbPort : cfg.smbPort;
        StringBuilder sb = new StringBuilder();
        sb.append("Device: ").append(cfg.deviceName).append("   IP: ").append(ip).append("\n\n");
        sb.append("WINDOWS - FTP (File Explorer address bar):\n");
        sb.append("  ftp://").append(u.username).append(':').append(pw).append('@').append(ip).append(':').append(fp).append("/\n\n");
        sb.append("WINDOWS - SMB (Map network drive / Run):\n");
        sb.append("  \\\\").append(ip).append("\\TeleDrive\n");
        sb.append("  \\\\").append(ip).append("\\Local\n");
        sb.append("  \\\\").append(ip).append("\\Telegram\n");
        sb.append("  \\\\").append(ip).append("\\Mounts\n");
        sb.append("  port: ").append(sp).append("   user: ").append(u.username).append("   password: ").append(pw).append("\n\n");
        sb.append("ANDROID (MiXplorer / CX / FX / ES file managers):\n");
        sb.append("  FTP:  host ").append(ip).append("  port ").append(fp).append("  user ").append(u.username).append("  password ").append(pw).append("\n");
        sb.append("  SMB:  host ").append(ip).append("  port ").append(sp).append("  user ").append(u.username).append("  password ").append(pw).append("\n");
        sb.append("  folder: /  (Local, Telegram, Mounts)\n");
        sb.append("\nTelegram drive in system file manager: Mounts tab -> \"Open in file manager\" (root \"Telegram\").");
        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(12);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView sc = new ScrollView(this);
        sc.addView(tv);
        new AlertDialog.Builder(this).setTitle("Connect as " + u.username).setView(sc).setPositiveButton("Close", null).show();
    }

    private void updateShareStatusTexts() {
        if (shareServiceText == null) return;
        shareServiceText.setText("Sharing service: " + (AppState.serviceRunning ? "RUNNING" : "STOPPED"));
        shareServiceText.setTextColor(AppState.serviceRunning ? colSuccess() : colDanger());
        boolean localOk = Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
                : checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        String lp = (cfg != null ? cfg.localPath : "");
        if (lp == null || lp.isEmpty()) lp = MountRegistry.localRoot(this).getAbsolutePath();
        if (shareLocalPath != null) {
            shareLocalPath.setText("Local folder: " + MountRegistry.localRoot(this).getAbsolutePath()
                    + (localOk ? "  (full storage access)" : "  (app folder only - grant access for full storage)"));
        }
        shareFtpStatus.setText(AppState.ftpRunning ? ("Listening on 0.0.0.0:" + AppState.ftpPort + "  users: " + cfg.users.size())
                : (AppState.ftpError.isEmpty() ? "Stopped" : ("Error: " + AppState.ftpError)));
        shareSmbStatus.setText(AppState.smbRunning ? ("Listening on 0.0.0.0:" + AppState.smbPort + "  users: " + cfg.users.size())
                : (AppState.smbError.isEmpty() ? "Stopped" : ("Error: " + AppState.smbError)));
        // Reflect the effective (fallback) port when a privileged port like 445 could not be bound.
        if (shareFtpPort != null && AppState.ftpRunning && AppState.ftpPort != cfg.ftpPort
                && String.valueOf(cfg.ftpPort).equals(shareFtpPort.getText().toString().trim())) {
            shareFtpPort.setText(String.valueOf(AppState.ftpPort));
        }
        if (shareSmbPort != null && AppState.smbRunning && AppState.smbPort != cfg.smbPort
                && String.valueOf(cfg.smbPort).equals(shareSmbPort.getText().toString().trim())) {
            shareSmbPort.setText(String.valueOf(AppState.smbPort));
        }
        if (shareS3Status != null) {
            shareS3Status.setText(AppState.s3Running
                    ? ("Listening on 0.0.0.0:" + AppState.s3Port + "  endpoint: http://" + lanIp() + ":" + AppState.s3Port)
                    : (AppState.s3Error.isEmpty() ? "Stopped" : ("Error: " + AppState.s3Error)));
        }
        if (shareS3Port != null && AppState.s3Running && AppState.s3Port != cfg.s3Port
                && String.valueOf(cfg.s3Port).equals(shareS3Port.getText().toString().trim())) {
            shareS3Port.setText(String.valueOf(AppState.s3Port));
        }
    }

    private void applyShare(Object[] ui, boolean restart) {
        cfg = AppState.cfg(this);
        if (ui != null) {
            CompoundButton ftpOn = (CompoundButton) ui[0];
            EditText ftpPortE = (EditText) ui[1];
            CompoundButton smbOn = (CompoundButton) ui[2];
            EditText smbPortE = (EditText) ui[3];
            CompoundButton localOn = (CompoundButton) ui[4];
            CompoundButton mountsOn = (CompoundButton) ui[5];
            CompoundButton telegramOn = (CompoundButton) ui[6];
            CompoundButton s3On = ui.length > 7 ? (CompoundButton) ui[7] : null;
            EditText s3PortE = ui.length > 8 ? (EditText) ui[8] : null;
            EditText s3AkE = ui.length > 9 ? (EditText) ui[9] : null;
            EditText s3SkE = ui.length > 10 ? (EditText) ui[10] : null;
            cfg.ftpEnabled = ftpOn.isChecked();
            cfg.smbEnabled = smbOn.isChecked();
            cfg.shareLocal = localOn.isChecked();
            cfg.shareMounts = mountsOn.isChecked();
            cfg.shareTelegram = telegramOn.isChecked();
            try { cfg.ftpPort = Integer.parseInt(ftpPortE.getText().toString().trim()); } catch (Exception e) { cfg.ftpPort = 2121; }
            try { cfg.smbPort = Integer.parseInt(smbPortE.getText().toString().trim()); } catch (Exception e) { cfg.smbPort = 445; }
            if (cfg.ftpPort <= 0 || cfg.ftpPort > 65535) cfg.ftpPort = 2121;
            if (cfg.smbPort <= 0 || cfg.smbPort > 65535) cfg.smbPort = 445;
            if (s3On != null) cfg.s3Enabled = s3On.isChecked();
            if (s3PortE != null) {
                try { cfg.s3Port = Integer.parseInt(s3PortE.getText().toString().trim()); } catch (Exception e) { cfg.s3Port = 9000; }
                if (cfg.s3Port <= 0 || cfg.s3Port > 65535) cfg.s3Port = 9000;
            }
            if (s3AkE != null) {
                String ak = s3AkE.getText().toString().trim();
                if (!ak.isEmpty() && !ak.matches(".*[,\\s].*")) cfg.s3AccessKey = ak;
                else if (!ak.isEmpty()) toast("Access key cannot contain commas or spaces — kept the previous key");
            }
            if (s3SkE != null) {
                String sk = s3SkE.getText().toString().trim();
                if (sk.length() >= 8 && !sk.matches(".*[,\\s].*")) cfg.s3SecretKey = sk;
                else if (!sk.isEmpty()) toast("Secret key must be at least 8 characters, no commas or spaces — kept the previous key");
            }
            cfg.localPath = MountRegistry.localRoot(this).getAbsolutePath();
            AppState.save(this);
        }
        if (restart) {
            if (AppState.serviceRunning) TeleDriveService.restart(this);
            else if (cfg.ftpEnabled || cfg.smbEnabled || cfg.s3Enabled) TeleDriveService.start(this);
            handler.postDelayed(() -> { if (tab == 2) { updateShareStatusTexts(); } if (tab == 3) refreshStatus(); }, 800);
        }
    }

    private void userEditDialog(final ShareUser existing) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText user = edit(existing == null ? "" : existing.username, "Username");
        final EditText pass = edit("", existing == null ? "Password" : "New password (blank = keep current)");
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final CheckBox ro = new CheckBox(this);
        ro.setText("Read-only (cannot upload, delete or rename)");
        ro.setChecked(existing != null && existing.readOnly);
        styleCheckBox(ro);
        final CheckBox allowLocal = new CheckBox(this);
        allowLocal.setText("Allow phone local drive");
        allowLocal.setChecked(existing == null || existing.allowLocal);
        styleCheckBox(allowLocal);
        final CheckBox allowMounts = new CheckBox(this);
        allowMounts.setText("Allow mounted remote drives");
        allowMounts.setChecked(existing == null || existing.allowMounts);
        styleCheckBox(allowMounts);
        final CheckBox allowTelegram = new CheckBox(this);
        allowTelegram.setText("Allow Telegram folder");
        allowTelegram.setChecked(existing == null || existing.allowTelegram);
        styleCheckBox(allowTelegram);
        box.addView(label("Username"));
        box.addView(user);
        box.addView(label("Password"));
        box.addView(pass);
        box.addView(ro);
        box.addView(allowLocal);
        box.addView(allowMounts);
        box.addView(allowTelegram);

        new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add account" : "Edit account")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String name = user.getText().toString().trim();
                    String pw = pass.getText().toString();
                    if (name.isEmpty() || name.contains(" ") || name.contains("|")) { toast("Invalid username"); return; }
                    if (existing == null && pw.isEmpty()) { toast("Password is required"); return; }
                    if (existing != null && !existing.username.equalsIgnoreCase(name) && cfg.userByName(name) != null) {
                        toast("Username already exists"); return;
                    }
                    ShareUser u;
                    if (existing == null) {
                        u = ShareUser.create(name, pw, ro.isChecked(), allowLocal.isChecked(), allowMounts.isChecked(), allowTelegram.isChecked());
                        cfg.users.add(u);
                    } else {
                        u = existing;
                        u.username = name;
                        u.readOnly = ro.isChecked();
                        u.allowLocal = allowLocal.isChecked();
                        u.allowMounts = allowMounts.isChecked();
                        u.allowTelegram = allowTelegram.isChecked();
                        if (!pw.isEmpty()) {
                            u.salt = com.teledrive.android.core.Passwords.makeSalt();
                            u.hash = com.teledrive.android.core.Passwords.pbkdf2(pw, u.salt);
                            u.ntHash = com.teledrive.android.core.Passwords.ntHash(pw);
                        }
                    }
                    AppState.save(this);
                    restartServiceIfRunning();
                    refreshShare();
                    toast("Account saved");
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void pickUserForQr() {
        cfg = AppState.cfg(this);
        if (cfg.users.isEmpty()) { toast("Add an account first"); return; }
        final String[] names = new String[cfg.users.size()];
        for (int i = 0; i < names.length; i++) names[i] = cfg.users.get(i).username;
        new AlertDialog.Builder(this).setTitle("Login QR for which account?").setItems(names, (d, which) -> promptPasswordForQr(names[which])).show();
    }

    private void promptPasswordForQr(final String username) {
        final EditText pw = new EditText(this);
        pw.setHint("Password of " + username);
        pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(pw, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(note("The password is only put inside the QR image you share; it is not stored in plain text."));
        new AlertDialog.Builder(this).setTitle("Share login via QR").setView(box)
                .setPositiveButton("Show QR", (d, w) -> {
                    String password = pw.getText().toString();
                    if (password.isEmpty()) { toast("Password required"); return; }
                    cfg = AppState.cfg(this);
                    String payload = QrPayload.buildServer(cfg.deviceName, lanIp(),
                            AppState.ftpRunning ? AppState.ftpPort : (cfg.ftpEnabled ? cfg.ftpPort : 0),
                            AppState.smbRunning ? AppState.smbPort : (cfg.smbEnabled ? cfg.smbPort : 0),
                            username, password, cfg.shareMounts && !cfg.profiles.isEmpty() ? "Mounts" : "Mounts");
                    showQrDialog("Scan to log in to " + cfg.deviceName, payload);
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void showQrDialog(String title, String payload) {
        try {
            int size = dp(280);
            int[] px = QrCodec.encode(payload, size);
            Bitmap bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(16), dp(12), dp(16), dp(8));
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            box.addView(iv);
            TextView tv = new TextView(this);
            tv.setText("On the PC or another TeleDrive device, choose QR login and scan this code. It contains this device's IP, FTP/SMB ports, account and the password you entered.");
            tv.setTextSize(12);
            tv.setPadding(0, dp(10), 0, 0);
            box.addView(tv);
            Button saveQr = smallButton("Save QR image");
            saveQr.setOnClickListener(v -> saveQrImage(payload, "teledrive-login-qr"));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(8);
            box.addView(saveQr, slp);
            ScrollView sc = new ScrollView(this);
            sc.addView(box);
            new AlertDialog.Builder(this).setTitle(title).setView(sc).setPositiveButton("Done", null).show();
        } catch (Exception e) {
            toast("Could not create QR: " + msg(e));
        }
    }

    // ---------- Status tab ----------

    private View buildStatusTab() {
        ScrollView sc = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(10), dp(14), dp(24));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = primaryButton("Refresh");
        refresh.setOnClickListener(v -> refreshStatus());
        Button restart = smallButton("Restart sharing");
        restart.setOnClickListener(v -> { applyShare(null, true); handler.postDelayed(this::refreshStatus, 800); });
        row.addView(refresh, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.leftMargin = dp(8);
        row.addView(restart, rlp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(12);
        box.addView(row, rowLp);

        statusText = new TextView(this);
        statusText.setTextSize(12);
        statusText.setTypeface(Typeface.MONOSPACE);
        statusText.setTextColor(colFg());
        statusText.setLineSpacing(dp(2), 1f);
        LinearLayout c1 = newCard();
        c1.addView(cardTitle("Service overview"));
        c1.addView(statusText);
        addCard(box, c1);

        sessionsText = new TextView(this);
        sessionsText.setTextSize(12);
        sessionsText.setTypeface(Typeface.MONOSPACE);
        sessionsText.setTextColor(colFg());
        sessionsText.setLineSpacing(dp(2), 1f);
        LinearLayout c2 = newCard();
        c2.addView(cardTitle("Sessions & profiles"));
        c2.addView(sessionsText);
        addCard(box, c2);

        peersText = new TextView(this);
        peersText.setTextSize(12);
        peersText.setTypeface(Typeface.MONOSPACE);
        peersText.setTextColor(colFg());
        peersText.setLineSpacing(dp(2), 1f);
        LinearLayout c3 = newCard();
        c3.addView(cardTitle("Nearby devices"));
        c3.addView(peersText);
        addCard(box, c3);

        logsText = new TextView(this);
        logsText.setTextSize(11);
        logsText.setTypeface(Typeface.MONOSPACE);
        logsText.setTextColor(colLabel());
        logsText.setLineSpacing(dp(1), 1f);
        LinearLayout c4 = newCard();
        c4.addView(cardTitle("Recent activity"));
        c4.addView(logsText);
        addCard(box, c4);

        sc.addView(box);
        return sc;
    }

    private void refreshStatus() {
        if (statusText == null) return;
        cfg = AppState.cfg(this);
        StringBuilder sb = new StringBuilder();
        sb.append("Service: ").append(AppState.serviceRunning ? "RUNNING" : "STOPPED").append('\n');
        sb.append("FTP: ").append(AppState.ftpRunning ? ("listening 0.0.0.0:" + AppState.ftpPort) : (AppState.ftpError.isEmpty() ? (cfg.ftpEnabled ? "starting/failed" : "disabled") : ("error: " + AppState.ftpError))).append('\n');
        sb.append("SMB: ").append(AppState.smbRunning ? ("listening 0.0.0.0:" + AppState.smbPort) : (AppState.smbError.isEmpty() ? (cfg.smbEnabled ? "starting/failed" : "disabled") : ("error: " + AppState.smbError))).append('\n');
        sb.append("S3: ").append(AppState.s3Running ? ("listening 0.0.0.0:" + AppState.s3Port) : (AppState.s3Error.isEmpty() ? (cfg.s3Enabled ? "starting/failed" : "disabled") : ("error: " + AppState.s3Error))).append('\n');
        sb.append("LAN discovery: ").append(AppState.discoveryRunning ? "broadcasting" : "off").append('\n');
        sb.append("Local share: ").append(cfg.shareLocal ? MountRegistry.localRoot(this).getAbsolutePath() : "off").append('\n');
        sb.append("Mounts share: ").append(cfg.shareMounts ? "on" : "off").append("  profiles: ").append(cfg.profiles.size()).append('\n');
        sb.append("This device IP: ").append(lanIp()).append('\n');
        sb.append("Background mode: ").append(cfg.backgroundEnabled ? "enabled" : "disabled")
                .append("  battery optimization: ").append(ignoringBatteryOptimizations() ? "unrestricted" : "restricted").append('\n');
        sb.append("Backup & sync: ").append(SyncEngine.summary())
                .append("  folders: ").append(cfg.backups.size())
                .append("  conflicts: ").append(SyncEngine.conflictCount()).append('\n');
        sb.append("Uploads: ").append(UploadQueue.summary());
        statusText.setText(sb.toString());

        StringBuilder sess = new StringBuilder("Active sessions:\n");
        List<AppState.SessionRow> rows = AppState.sessions();
        if (rows.isEmpty()) sess.append("  (none)\n");
        else for (AppState.SessionRow r : rows) {
            sess.append("  ").append(r.protocol).append("  ").append(r.user).append("  from ").append(r.ip)
                    .append("  since ").append(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(r.since))).append('\n');
        }
        StringBuilder mp = new StringBuilder("Mounted profiles:\n");
        if (cfg.profiles.isEmpty()) mp.append("  (none)\n");
        else for (Config.Profile p : cfg.profiles) mp.append("  ").append(p.name).append("  ").append(p.summary()).append(p.mount ? "  [mounted]" : "  [off]").append('\n');
        sessionsText.setText(sess.append('\n').append(mp).toString());

        StringBuilder peers = new StringBuilder("Discovered nearby TeleDrive devices:\n");
        List<AppState.Peer> ps = new ArrayList<>(AppState.peers.values());
        if (ps.isEmpty()) peers.append("  (none yet - make sure the other device is on the same Wi-Fi and sharing)\n");
        else for (AppState.Peer p : ps) {
            peers.append("  ").append(p.name).append("  ").append(p.host)
                    .append(p.ftpPort > 0 ? ("  FTP:" + p.ftpPort) : "")
                    .append(p.smbPort > 0 ? ("  SMB:" + p.smbPort) : "").append('\n');
        }
        peersText.setText(peers.toString());

        StringBuilder logs = new StringBuilder("Log:\n");
        synchronized (AppState.logs) {
            int from = Math.max(0, AppState.logs.size() - 40);
            for (int i = from; i < AppState.logs.size(); i++) logs.append(AppState.logs.get(i)).append('\n');
        }
        logsText.setText(logs.toString());
    }

    // ---------- Settings tab ----------

    private View buildSettingsTab() {
        ScrollView sc = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(10), dp(14), dp(24));

        // ---------- Device ----------
        box.addView(section("Device"));
        LinearLayout devCard = newCard();
        devCard.addView(label("Device name"));
        final EditText dev = edit(cfg.deviceName, "Device name");
        settingsDevice = dev;
        devCard.addView(dev);
        Button saveDev = primaryButton("Save device name");
        saveDev.setOnClickListener(v -> {
            cfg = AppState.cfg(this);
            cfg.deviceName = dev.getText().toString().trim().isEmpty() ? "Android" : dev.getText().toString().trim();
            AppState.save(this);
            restartServiceIfRunning();
            toast("Device name saved");
        });
        LinearLayout.LayoutParams devLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        devLp.topMargin = dp(10);
        devCard.addView(saveDev, devLp);
        addCard(box, devCard);

        // ---------- Appearance ----------
        box.addView(section("Appearance"));
        LinearLayout themeCard = newCard();
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] themeModes = {"auto", "light", "dark"};
        String[] themeLabels = {"Auto", "Light", "Dark"};
        String curMode = cfg.theme == null ? "auto" : cfg.theme.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < themeModes.length; i++) {
            final String mode = themeModes[i];
            Button tb = mode.equals(curMode) ? primaryButton(themeLabels[i]) : smallButton(themeLabels[i]);
            tb.setOnClickListener(v -> setThemeMode(mode));
            if (i > 0) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.leftMargin = dp(8);
                themeRow.addView(tb, lp);
            } else {
                themeRow.addView(tb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
        }
        themeCard.addView(themeRow);
        addCard(box, themeCard);

        // ---------- Telegram accounts ----------
        box.addView(section("Telegram accounts"));
        tgAccountsBox = new LinearLayout(this);
        tgAccountsBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(tgAccountsBox);
        Button addTg = primaryButton("Add Telegram account");
        addTg.setOnClickListener(v -> editTgAccountDialog(null));
        LinearLayout.LayoutParams addTgLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addTgLp.bottomMargin = dp(12);
        box.addView(addTg, addTgLp);
        refreshTgAccounts();

        // ---------- Background operation ----------
        box.addView(section("Background operation"));
        LinearLayout bgCard = newCard();
        bgToggle = toggleRow(bgCard, "Run continuously in the background", null, cfg.backgroundEnabled, (buttonView, isChecked) -> setBackgroundEnabled(isChecked));
        bgStatusText = new TextView(this);
        bgStatusText.setTextSize(12);
        bgStatusText.setTextColor(colNote());
        bgStatusText.setLineSpacing(dp(2), 1f);
        bgStatusText.setPadding(0, 0, 0, dp(8));
        bgCard.addView(bgStatusText);
        LinearLayout bgRow = new LinearLayout(this);
        bgRow.setOrientation(LinearLayout.HORIZONTAL);
        Button bgPerm = smallButton("Allow background");
        bgPerm.setOnClickListener(v -> showBatteryOptimizationGuide());
        Button bgAppInfo = smallButton("App info / battery");
        bgAppInfo.setOnClickListener(v -> openAppDetailsSettings());
        bgRow.addView(bgPerm, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        blp.leftMargin = dp(8);
        bgRow.addView(bgAppInfo, blp);
        bgCard.addView(bgRow);
        addCard(box, bgCard);
        refreshBgStatus();

        // ---------- Telegram backup & sync ----------
        box.addView(section("Telegram backup & sync"));
        LinearLayout syncCard = newCard();
        backupListBox = new LinearLayout(this);
        backupListBox.setOrientation(LinearLayout.VERTICAL);
        syncCard.addView(backupListBox);
        conflictBox = new LinearLayout(this);
        conflictBox.setOrientation(LinearLayout.VERTICAL);
        syncCard.addView(conflictBox);
        LinearLayout bkRow = new LinearLayout(this);
        bkRow.setOrientation(LinearLayout.HORIZONTAL);
        Button addBk = primaryButton("Add backup folder");
        addBk.setOnClickListener(v -> pickBackupFolder());
        Button syncNow = smallButton("Sync now");
        syncNow.setOnClickListener(v -> {
            SyncEngine.start(this);
            SyncEngine.requestSync();
            toast("Sync requested");
            refreshBackups();
        });
        bkRow.addView(addBk, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams synlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        synlp.leftMargin = dp(8);
        bkRow.addView(syncNow, synlp);
        LinearLayout.LayoutParams bklp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bklp.topMargin = dp(4);
        syncCard.addView(bkRow, bklp);
        syncSummaryText = new TextView(this);
        syncSummaryText.setTextSize(12);
        syncSummaryText.setTextColor(colNote());
        syncSummaryText.setPadding(0, dp(8), 0, 0);
        syncCard.addView(syncSummaryText);
        addCard(box, syncCard);

        // ---------- Transfers (upload queue) ----------
        box.addView(section("Transfers (Telegram uploads)"));
        LinearLayout upCard = newCard();
        uploadsSummaryText = new TextView(this);
        uploadsSummaryText.setTextSize(14);
        uploadsSummaryText.setTypeface(Typeface.DEFAULT_BOLD);
        uploadsSummaryText.setTextColor(colFg());
        upCard.addView(uploadsSummaryText);
        toggleRow(upCard, "Show new files in Files list", null, cfg.showPendingUploads, (buttonView, isChecked) -> {
            cfg = AppState.cfg(this);
            cfg.showPendingUploads = isChecked;
            AppState.save(this);
            refreshPendingInFiles();
        });
        LinearLayout upRow = new LinearLayout(this);
        upRow.setOrientation(LinearLayout.HORIZONTAL);
        Button pauseAll = smallButton("Pause all");
        pauseAll.setOnClickListener(v -> { UploadQueue.pauseAll(); refreshUploads(); toast("All uploads paused"); });
        Button resumeAll = smallButton("Resume all");
        resumeAll.setOnClickListener(v -> { UploadQueue.resumeAll(); refreshUploads(); toast("Uploads resumed"); });
        Button retryFailed = smallButton("Retry failed");
        retryFailed.setOnClickListener(v -> { UploadQueue.retryFailed(); refreshUploads(); toast("Retrying failed uploads"); });
        upRow.addView(pauseAll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.leftMargin = dp(6);
        upRow.addView(resumeAll, rlp);
        LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rtlp.leftMargin = dp(6);
        upRow.addView(retryFailed, rtlp);
        LinearLayout.LayoutParams urowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        urowLp.bottomMargin = dp(8);
        upCard.addView(upRow, urowLp);
        uploadsBox = new LinearLayout(this);
        uploadsBox.setOrientation(LinearLayout.VERTICAL);
        upCard.addView(uploadsBox);
        addCard(box, upCard);

        // ---------- About ----------
        box.addView(section("About"));
        LinearLayout aboutCard = newCard();
        TextView about = new TextView(this);
        String ver = "?";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) { }
        about.setText("TeleDrive for Android " + ver + "\nUpdates are downloaded from GitHub and install over the current version (your settings and accounts stay).");
        about.setTextSize(12);
        about.setTextColor(colNote());
        about.setLineSpacing(dp(2), 1f);
        aboutCard.addView(about);
        Button checkUpdate = smallButton("Check for updates");
        checkUpdate.setOnClickListener(v -> checkForUpdates(true));
        LinearLayout.LayoutParams culp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        culp.topMargin = dp(10);
        aboutCard.addView(checkUpdate, culp);
        addCard(box, aboutCard);

        sc.addView(box);
        return sc;
    }

    private void refreshSettings() {
        cfg = AppState.cfg(this);
        if (settingsDevice != null) settingsDevice.setText(cfg.deviceName);
        if (bgToggle != null) {
            boolean on = cfg.backgroundEnabled;
            if (bgToggle.isChecked() != on) bgToggle.setChecked(on);
        }
        backupUiSig = null;
        conflictUiSig = null;
        uploadsUiSig = null;
        refreshBgStatus();
        refreshBackups();
        refreshUploads();
        refreshTgAccounts();
    }

    // ---------- Background operation ----------

    private boolean ignoringBatteryOptimizations() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private void refreshBgStatus() {
        if (bgStatusText == null) return;
        boolean ok = ignoringBatteryOptimizations();
        String s = "Service: " + (AppState.serviceRunning ? "running" : "stopped")
                + "  ·  Background mode: " + (cfg != null && cfg.backgroundEnabled ? "enabled" : "disabled")
                + "\nBattery optimization: " + (ok ? "unrestricted" : "restricted");
        bgStatusText.setText(s);
    }

    private void setBackgroundEnabled(boolean on) {
        cfg = AppState.cfg(this);
        cfg.backgroundEnabled = on;
        AppState.save(this);
        AppState.addLog("BG: background operation " + (on ? "enabled" : "disabled"));
        if (on) {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF); } catch (Exception ignored) { }
            }
            if (!AppState.serviceRunning) TeleDriveService.start(this); else TeleDriveService.restart(this);
            showBatteryOptimizationGuide();
        } else {
            toast("Background operation disabled");
        }
        refreshBgStatus();
    }

    /** Guided permission flow: explains why TeleDrive needs to be exempt from battery optimization. */
    private void showBatteryOptimizationGuide() {
        if (ignoringBatteryOptimizations()) {
            toast("Battery optimization is already disabled for TeleDrive");
            return;
        }
        String msg = "Android's battery optimization (Doze / App Standby) can freeze or stop apps that are not in the foreground, "
                + "even when they are running a background service.\n\n"
                + "TeleDrive needs to stay active so that:\n"
                + "  • FTP / SMB sharing keeps working when the screen is off\n"
                + "  • Folder backup & sync keeps watching for changes\n"
                + "  • Telegram uploads continue and can resume\n\n"
                + "Tap \"Disable optimization\" and choose \"Don't optimize\" / \"Unrestricted\" for TeleDrive in the system dialog. "
                + "You can turn this back on at any time in Android Settings > Battery > Battery optimization.";
        new AlertDialog.Builder(this)
                .setTitle("Allow TeleDrive to run in the background")
                .setMessage(msg)
                .setPositiveButton("Disable optimization", (d, w) -> requestIgnoreBatteryOptimization())
                .setNegativeButton("Not now", null)
                .setNeutralButton("Battery settings", (d, w) -> openBatterySettings())
                .show();
    }

    private void requestIgnoreBatteryOptimization() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            openBatterySettings();
        }
    }

    private void openBatterySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            openAppDetailsSettings();
        }
    }

    private void openAppDetailsSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            toast("Cannot open system settings");
        }
    }

    // ---------- Telegram backup & sync ----------

    private String policyLabel(String policy) {
        String p = SyncEngine.normalizePolicy(policy);
        if ("telegram".equals(p)) return POLICY_LABELS[1];
        if ("local".equals(p)) return POLICY_LABELS[2];
        return POLICY_LABELS[0];
    }

    private void refreshBackups() {
        if (backupListBox == null) return;
        cfg = AppState.cfg(this);
        StringBuilder sig = new StringBuilder();
        for (Config.BackupFolder b : cfg.backups) {
            sig.append(b.id).append('|').append(b.localPath).append('|').append(b.remotePath).append('|')
                    .append(b.policy).append('|').append(b.enabled).append(';');
        }
        if (!sig.toString().equals(backupUiSig)) {
            backupUiSig = sig.toString();
            backupListBox.removeAllViews();
            backupStatusViews.clear();
            if (cfg.backups.isEmpty()) {
                backupListBox.addView(note("No backup folders"));
            } else {
                for (final Config.BackupFolder b : cfg.backups) {
                    LinearLayout card = newInnerCard();
                    TextView title = new TextView(this);
                    title.setText(b.localPath);
                    title.setTextSize(13);
                    title.setTypeface(Typeface.MONOSPACE);
                    title.setTextColor(colFg());
                    title.setSingleLine(true);
                    title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    card.addView(title);
                    TextView sub = new TextView(this);
                    String remote = SyncEngine.remoteRootOf(b, new File(b.localPath));
                    String accFolder = "";
                    Config.TgAccount ba = cfg.tgAccountById(b.accountId);
                    if (ba != null) accFolder = "  \u00B7  account /" + Config.folderNameOf(ba);
                    sub.setText("Telegram folder: " + remote + accFolder + "\nPolicy: " + policyLabel(b.policy) + (b.enabled ? "" : "  \u00B7  disabled"));
                    sub.setTextSize(12);
                    sub.setTextColor(colSub());
                    sub.setPadding(0, dp(3), 0, 0);
                    card.addView(sub);
                    TextView st = new TextView(this);
                    st.setTextSize(12);
                    st.setTextColor(colNote());
                    st.setPadding(0, dp(4), 0, dp(6));
                    card.addView(st);
                    backupStatusViews.put(b.id, st);
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    Button edit = smallButton("Edit");
                    edit.setOnClickListener(v -> editBackupDialog(b, null));
                    Button now = smallButton("Sync now");
                    now.setOnClickListener(v -> { SyncEngine.start(this); SyncEngine.requestSync(); toast("Sync requested"); });
                    Button rm = dangerButton("Remove");
                    rm.setOnClickListener(v -> {
                        new AlertDialog.Builder(this).setTitle("Remove backup folder?")
                                .setMessage(b.localPath + " will no longer be synced. Files already on the phone and on Telegram are kept.")
                                .setPositiveButton("Remove", (d, w) -> {
                                    cfg = AppState.cfg(this);
                                    cfg.backups.remove(b);
                                    AppState.save(this);
                                    AppState.addLog("SYNC: removed backup folder " + b.localPath);
                                    backupUiSig = null;
                                    refreshBackups();
                                    toast("Backup folder removed");
                                })
                                .setNegativeButton("Cancel", null).show();
                    });
                    row.addView(edit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    LinearLayout.LayoutParams nowLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    nowLp.leftMargin = dp(6);
                    row.addView(now, nowLp);
                    LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    rmLp.leftMargin = dp(6);
                    row.addView(rm, rmLp);
                    card.addView(row);
                    addInner(backupListBox, card);
                }
            }
        }
        // live status lines
        for (Config.BackupFolder b : cfg.backups) {
            TextView st = backupStatusViews.get(b.id);
            if (st == null) continue;
            String s = SyncEngine.statusOf(b.id);
            long at = SyncEngine.lastScanOf(b.id);
            if (at > 0) s += "  ·  " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(at));
            st.setText(s);
        }
        if (syncSummaryText != null) {
            String sum = "Sync engine: " + SyncEngine.summary()
                    + (SyncEngine.lastScanAt() > 0 ? "  ·  last scan " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(SyncEngine.lastScanAt())) : "");
            syncSummaryText.setText(sum);
        }
        // conflicts
        List<SyncEngine.Conflict> cs = SyncEngine.conflicts();
        StringBuilder csig = new StringBuilder();
        for (SyncEngine.Conflict c : cs) csig.append(c.id).append(':').append(c.relPath).append(';');
        if (conflictBox != null && !csig.toString().equals(conflictUiSig)) {
            conflictUiSig = csig.toString();
            conflictBox.removeAllViews();
            for (final SyncEngine.Conflict c : cs) {
                LinearLayout card = newHighlightCard();
                TextView title = new TextView(this);
                title.setText("\u26A0 Conflict: " + c.relPath);
                title.setTextSize(14);
                title.setTypeface(Typeface.DEFAULT_BOLD);
                title.setTextColor(colFg());
                card.addView(title);
                TextView info = new TextView(this);
                String when = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(c.detectedAt));
                info.setText("Changed on the phone and on Telegram.\nPhone: " + (c.localExists ? formatSize(c.localSize) : "file deleted")
                        + "  \u00B7  Telegram: " + (c.remoteExists ? formatSize(c.remoteSize) : "file deleted")
                        + "\nFolder: " + c.backupLabel + "  \u00B7  detected " + when);
                info.setTextSize(12);
                info.setTextColor(colLabel());
                info.setPadding(0, dp(4), 0, dp(4));
                card.addView(info);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                Button keepLocal = smallButton("Keep local");
                keepLocal.setOnClickListener(v -> { SyncEngine.resolveConflict(c.id, "local"); toast("Keeping the phone version"); handler.postDelayed(this::refreshBackups, 1500); });
                Button keepRemote = smallButton("Keep Telegram");
                keepRemote.setOnClickListener(v -> { SyncEngine.resolveConflict(c.id, "remote"); toast("Keeping the Telegram version"); handler.postDelayed(this::refreshBackups, 1500); });
                Button keepBoth = smallButton("Keep both");
                keepBoth.setOnClickListener(v -> { SyncEngine.resolveConflict(c.id, "both"); toast("Keeping both versions"); handler.postDelayed(this::refreshBackups, 1500); });
                row.addView(keepLocal, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                LinearLayout.LayoutParams k2lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                k2lp.leftMargin = dp(6);
                row.addView(keepRemote, k2lp);
                LinearLayout.LayoutParams k3lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                k3lp.leftMargin = dp(6);
                row.addView(keepBoth, k3lp);
                card.addView(row);
                addInner(conflictBox, card);
            }
        }
    }

    /** In-app folder browser used to pick the local folder for a backup. */
    private void pickBackupFolder() {
        final File ext = Environment.getExternalStorageDirectory();
        final File[] cur = { ext != null ? ext : getFilesDir() };
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final TextView pathTv = new TextView(this);
        pathTv.setTypeface(Typeface.MONOSPACE);
        pathTv.setTextSize(13);
        pathTv.setTextColor(colFg());
        pathTv.setPadding(0, 0, 0, dp(6));
        box.addView(pathTv);
        final List<File> dirs = new ArrayList<>();
        final ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<String>()) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                if (v instanceof TextView) ((TextView) v).setTextColor(colFg());
                return v;
            }
        };
        final ListView list = new ListView(this);
        list.setAdapter(ad);
        box.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        final Runnable[] reload = new Runnable[1];
        reload[0] = () -> {
            File d = cur[0];
            pathTv.setText(d.getAbsolutePath());
            dirs.clear();
            ad.clear();
            File parent = d.getParentFile();
            if (parent != null && parent.canRead()) ad.add("\u2B06  ..  (" + parent.getName() + ")");
            else ad.add("\u2B06  ..  (up)");
            dirs.add(parent);
            File[] kids = d.listFiles();
            if (kids != null) {
                List<File> sub = new ArrayList<>();
                for (File f : kids) {
                    if (f.isDirectory() && !f.getName().startsWith(".")) sub.add(f);
                }
                Collections.sort(sub, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File f : sub) {
                    dirs.add(f);
                    ad.add("\uD83D\uDCC1  " + f.getName());
                }
            }
            ad.notifyDataSetChanged();
        };
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= dirs.size()) return;
            File target = dirs.get(position);
            if (target != null && target.canRead()) {
                cur[0] = target;
                reload[0].run();
            }
        });
        reload[0].run();
        new AlertDialog.Builder(this)
                .setTitle("Choose a folder to back up")
                .setView(box)
                .setPositiveButton("Select this folder", (d, w) -> editBackupDialog(null, cur[0]))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void editBackupDialog(final Config.BackupFolder existing, File chosen) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), 0);
        box.addView(label("Local folder on this phone"));
        final EditText localEd = edit(existing != null ? existing.localPath : (chosen == null ? "" : chosen.getAbsolutePath()), "/storage/emulated/0/Folder");
        localEd.setTextSize(13);
        box.addView(localEd);
        box.addView(label("Telegram folder (inside the Telegram drive)"));
        String defaultRemote = existing != null ? existing.remotePath
                : "/Sync/" + (chosen != null ? chosen.getName() : "Folder");
        final EditText remoteEd = edit(defaultRemote, "/Sync/Folder");
        remoteEd.setTextSize(13);
        box.addView(remoteEd);
        // Link the backup to one of the linked Telegram accounts (folder names on the home page).
        cfg = AppState.cfg(this);
        List<Config.TgAccount> linkedAccounts = new ArrayList<>();
        for (Config.TgAccount a : cfg.tgAccounts) if (MountRegistry.telegram(this, a) != null) linkedAccounts.add(a);
        final String[] accIds = new String[linkedAccounts.size()];
        final Spinner accSp = new Spinner(this);
        if (!linkedAccounts.isEmpty()) {
            box.addView(label("Telegram account"));
            List<String> accNames = new ArrayList<>();
            int presel = 0;
            for (int i = 0; i < linkedAccounts.size(); i++) {
                Config.TgAccount a = linkedAccounts.get(i);
                accIds[i] = a.id;
                accNames.add("/" + Config.folderNameOf(a) + (a.username == null || a.username.isEmpty() ? "" : "  (@" + a.username + ")"));
                if (existing != null && a.id.equals(existing.accountId)) presel = i;
            }
            ArrayAdapter<String> accAda = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, accNames) {
                @Override public View getView(int position, View convertView, ViewGroup parent) {
                    View v = super.getView(position, convertView, parent);
                    if (v instanceof TextView) {
                        ((TextView) v).setTextColor(colFg());
                        ((TextView) v).setTextSize(13);
                    }
                    return v;
                }
            };
            accAda.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            accSp.setAdapter(accAda);
            accSp.setSelection(presel);
            box.addView(accSp);
        }
        box.addView(label("Storage policy"));
        final Spinner sp = new Spinner(this);
        ArrayAdapter<String> spa = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, POLICY_LABELS) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                if (v instanceof TextView) {
                    ((TextView) v).setTextColor(colFg());
                    ((TextView) v).setTextSize(13);
                }
                return v;
            }
        };
        spa.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(spa);
        int sel = 0;
        String curPolicy = SyncEngine.normalizePolicy(existing != null ? existing.policy : "both");
        for (int i = 0; i < POLICY_VALUES.length; i++) if (POLICY_VALUES[i].equals(curPolicy)) sel = i;
        sp.setSelection(sel);
        box.addView(sp);
        final TextView desc = new TextView(this);
        desc.setTextSize(12);
        desc.setTextColor(colNote());
        desc.setPadding(0, dp(4), 0, dp(4));
        desc.setText(POLICY_DESCRIPTIONS[sel]);
        box.addView(desc);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < POLICY_DESCRIPTIONS.length) desc.setText(POLICY_DESCRIPTIONS[position]);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        final CheckBox enabled = new CheckBox(this);
        enabled.setText("Enabled (sync this folder automatically)");
        enabled.setChecked(existing == null || existing.enabled);
        styleCheckBox(enabled);
        box.addView(enabled);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add backup folder" : "Edit backup folder")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    String lp = localEd.getText().toString().trim();
                    String rp = Vfs.norm(remoteEd.getText().toString().trim().isEmpty() ? ("/Sync/" + new File(lp).getName()) : remoteEd.getText().toString().trim());
                    if (lp.isEmpty()) { toast("Enter the local folder path"); return; }
                    File lf = new File(lp);
                    if (!lf.isDirectory()) { toast("Local folder does not exist: " + lp); return; }
                    if (Vfs.norm(lp).equals("/")) { toast("Choose a folder, not the whole root"); return; }
                    if (rp.equals("/")) { toast("Enter a Telegram folder name, e.g. /Sync/" + lf.getName()); return; }
                    int pos = sp.getSelectedItemPosition();
                    String policy = pos >= 0 && pos < POLICY_VALUES.length ? POLICY_VALUES[pos] : "both";
                    cfg = AppState.cfg(this);
                    Config.BackupFolder b = existing != null ? cfg.backupById(existing.id) : null;
                    if (b == null) {
                        b = new Config.BackupFolder();
                        cfg.backups.add(b);
                    }
                    b.localPath = lf.getAbsolutePath();
                    b.remotePath = rp;
                    b.policy = policy;
                    b.enabled = enabled.isChecked();
                    if (accIds.length > 0) {
                        int ap = accSp.getSelectedItemPosition();
                        if (ap >= 0 && ap < accIds.length) b.accountId = accIds[ap];
                    }
                    AppState.save(this);
                    AppState.addLog("SYNC: " + (existing == null ? "added" : "updated") + " backup folder " + b.localPath
                            + " <-> Telegram " + b.remotePath + " [" + b.policy + "]");
                    SyncEngine.start(this);
                    SyncEngine.requestSync();
                    if (!AppState.serviceRunning) TeleDriveService.start(this);
                    backupUiSig = "";
                    refreshBackups();
                    toast("Backup folder saved");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- Transfers (upload queue) ----------

    private void refreshUploads() {
        if (uploadsBox == null) return;
        if (uploadsSummaryText != null) {
            uploadsSummaryText.setText("Queue: " + UploadQueue.summary());
        }
        List<UploadQueue.Job> jobs = UploadQueue.snapshot();
        StringBuilder sig = new StringBuilder();
        for (UploadQueue.Job j : jobs) sig.append(j.id).append(':').append(j.status).append(':').append(j.attempts).append(':').append(j.msgId > 0 ? "i" : "").append(';');
        if (!sig.toString().equals(uploadsUiSig)) {
            uploadsUiSig = sig.toString();
            uploadsBox.removeAllViews();
            jobProgressViews.clear();
            jobRetryViews.clear();
            if (jobs.isEmpty()) {
                uploadsBox.addView(note("No transfers"));
            } else {
                for (final UploadQueue.Job j : jobs) {
                    LinearLayout card = newInnerCard();
                    TextView tv = new TextView(this);
                    tv.setTextSize(12);
                    tv.setTextColor(colFg());
                    tv.setTypeface(Typeface.MONOSPACE);
                    card.addView(tv);
                    jobProgressViews.put(j.id, tv);
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    Button cancel = dangerButton("Cancel");
                    cancel.setOnClickListener(v -> { UploadQueue.removeJob(j.id); uploadsUiSig = null; refreshUploads(); });
                    row.addView(cancel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    if ("failed".equals(j.status)) {
                        Button retry = smallButton("Retry");
                        retry.setOnClickListener(v -> { UploadQueue.retryFailed(); uploadsUiSig = null; refreshUploads(); });
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        rlp.leftMargin = dp(6);
                        row.addView(retry, rlp);
                        jobRetryViews.put(j.id, retry);
                    }
                    LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rowLp.topMargin = dp(6);
                    card.addView(row, rowLp);
                    addInner(uploadsBox, card);
                }
            }
        }
        for (UploadQueue.Job j : jobs) {
            TextView tv = jobProgressViews.get(j.id);
            if (tv == null) continue;
            StringBuilder sb = new StringBuilder();
            sb.append(j.name).append("  [").append(j.status.toUpperCase(Locale.ROOT)).append("]\n");
            sb.append("-> ").append(UploadQueue.toDisplayPath(j)).append('\n');
            sb.append(j.percent()).append("%  ").append(formatSize(j.done)).append(" / ").append(formatSize(j.size));
            if (j.totalParts > 1) sb.append("  ·  part ").append(j.nextPart).append('/').append(j.totalParts);
            if (j.attempts > 0 && !"failed".equals(j.status)) sb.append("  ·  attempt ").append(j.attempts);
            if (j.error != null && !j.error.isEmpty()) sb.append('\n').append(j.error);
            tv.setText(sb.toString());
        }
    }

    // ---------- Telegram backup & sync (end) ----------

    private String themeLabel(String mode) {
        if ("dark".equalsIgnoreCase(mode)) return "Dark";
        if ("light".equalsIgnoreCase(mode)) return "Light";
        return "Auto (system)";
    }

    private void setThemeMode(String mode) {
        cfg = AppState.cfg(this);
        cfg.theme = mode;
        AppState.save(this);
        reopenTab = 4;
        recreate();
    }

    // ---------- Telegram account QR linking ----------

    private String maskSecret(String s) {
        if (s == null || s.isEmpty()) return "(not set)";
        if (s.length() <= 8) return "\u2022\u2022\u2022\u2022";
        return s.substring(0, 4) + "\u2026" + s.substring(s.length() - 4);
    }

    /** Rebuilds the Telegram accounts list in Settings. */
    private void refreshTgAccounts() {
        if (tgAccountsBox == null) return;
        cfg = AppState.cfg(this);
        tgAccountsBox.removeAllViews();
        if (cfg.tgAccounts.isEmpty()) {
            tgAccountsBox.addView(note("No Telegram accounts"));
            return;
        }
        for (final Config.TgAccount acc : new ArrayList<>(cfg.tgAccounts)) {
            LinearLayout card = newCard();
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = new TextView(this);
            title.setText(Config.folderNameOf(acc));
            title.setTextSize(15);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(colFg());
            head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            boolean mounted = acc.linked() && MountRegistry.telegram(this, acc) != null;
            TextView badge = new TextView(this);
            badge.setText(mounted ? "LINKED" : "NOT LINKED");
            badge.setTextSize(10);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(mounted ? colSuccess() : colDanger());
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            badge.setBackground(roundedBg(((mounted ? colSuccess() : colDanger()) & 0x00FFFFFF) | 0x22000000, 20));
            head.addView(badge);
            card.addView(head);

            StringBuilder sb = new StringBuilder();
            sb.append("Home page folder: /").append(Config.folderNameOf(acc));
            if (mounted) sb.append("\n").append(acc.label());
            else if (acc.linked()) sb.append("\n").append(acc.label()).append(" (session missing — scan QR again)");
            else sb.append("\nNot linked");
            sb.append("\napi_id: ").append(acc.apiId)
                    .append("  \u00B7  api_hash: ").append(maskSecret(acc.apiHash));
            if (acc.linked() && acc.dcId > 0) {
                sb.append("\nDC").append(acc.dcId).append("  ").append(acc.host == null ? "" : acc.host);
                if (acc.linkedAt > 0) {
                    sb.append("  since ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(acc.linkedAt)));
                }
            }
            TextView sub = new TextView(this);
            sub.setText(sb.toString());
            sub.setTextSize(12);
            sub.setTextColor(colSub());
            sub.setLineSpacing(dp(2), 1f);
            sub.setPadding(0, dp(4), 0, dp(8));
            card.addView(sub);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button scan = mounted ? smallButton("Re-scan QR") : primaryButton("Scan QR");
            scan.setOnClickListener(v -> startTelegramQrLogin(acc));
            Button edit = smallButton("Edit");
            edit.setOnClickListener(v -> editTgAccountDialog(acc));
            Button del = dangerButton("Remove");
            del.setOnClickListener(v -> confirmRemoveTgAccount(acc));
            row.addView(scan, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));
            LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f);
            eLp.leftMargin = dp(6);
            row.addView(edit, eLp);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f);
            dLp.leftMargin = dp(6);
            row.addView(del, dLp);
            card.addView(row);
            addCard(tgAccountsBox, card);
        }
    }

    /** Add (existing == null) or edit one Telegram account: folder name, api_id, api_hash. */
    private void editTgAccountDialog(final Config.TgAccount existing) {
        cfg = AppState.cfg(this);
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);

        String defaultFolder;
        if (existing != null) defaultFolder = Config.folderNameOf(existing);
        else defaultFolder = cfg.uniqueTgFolder(cfg.tgAccounts.isEmpty() ? "Telegram" : "Telegram " + (cfg.tgAccounts.size() + 1));
        String prefillId = cfg.apiId == null ? "" : cfg.apiId;
        String prefillHash = cfg.apiHash == null ? "" : cfg.apiHash;
        if (!cfg.tgAccounts.isEmpty()) {
            prefillId = cfg.tgAccounts.get(0).apiId;
            prefillHash = cfg.tgAccounts.get(0).apiHash;
        }
        final EditText folder = edit(defaultFolder, "Home page folder name");
        folder.setHint("Home page folder name (e.g. Telegram, Work)");
        final EditText apiId = edit(existing != null ? existing.apiId : prefillId, "api_id");
        apiId.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText apiHash = edit(existing != null ? existing.apiHash : prefillHash, "api_hash");
        apiHash.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        box.addView(label("Folder name on the home page"));
        box.addView(folder);
        box.addView(label("Telegram api_id"));
        box.addView(apiId);
        box.addView(label("Telegram api_hash"));
        box.addView(apiHash);
        box.addView(note("The folder name appears on the home page (Files tab) and in file managers, FTP and SMB sharing. Each account has its own api_id, api_hash and Telegram login session. Get credentials at my.telegram.org > API development tools; everything is stored encrypted with a key held in the Android Keystore."));

        ScrollView sc = new ScrollView(this);
        sc.addView(box);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add Telegram account" : "Edit Telegram account")
                .setView(sc)
                .setPositiveButton(existing == null ? "Save & scan QR" : "Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        dlg.setOnShowListener(dd -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String f = folder.getText().toString().trim();
            String id = apiId.getText().toString().trim();
            String hash = apiHash.getText().toString().trim();
            cfg = AppState.cfg(this);
            String err = cfg.validateTgFolder(f, existing == null ? null : existing.id);
            if (err != null) { toast(err); return; }
            if (!TG_API_ID.matcher(id).matches()) { toast("api_id must be digits, e.g. 1234567"); return; }
            if (!TG_API_HASH.matcher(hash).matches()) { toast("api_hash must be 32 hex characters"); return; }
            Config.TgAccount acc;
            String oldFolder = null;
            boolean credsChanged = false;
            if (existing == null) {
                acc = new Config.TgAccount();
                acc.folderName = f;
                acc.apiId = id;
                acc.apiHash = hash;
                cfg.tgAccounts.add(acc);
            } else {
                acc = existing;
                oldFolder = Config.folderNameOf(acc);
                credsChanged = !acc.apiId.equals(id) || !acc.apiHash.equals(hash);
                acc.folderName = f;
                acc.apiId = id;
                acc.apiHash = hash;
            }
            AppState.save(this);
            dlg.dismiss();
            boolean renamed = oldFolder != null && !oldFolder.equals(f);
            if (renamed) {
                UploadQueue.renameAccountFolder(this, oldFolder, f);
                String oldPrefix = "/" + oldFolder;
                if (filesPath.equalsIgnoreCase(oldPrefix) || filesPath.toLowerCase(Locale.ROOT).startsWith((oldPrefix + "/").toLowerCase(Locale.ROOT))) {
                    filesPath = "/" + f + filesPath.substring(oldPrefix.length());
                }
            }
            MountRegistry.invalidateTelegram(acc.id);
            notifyRoots();
            restartServiceIfRunning();
            refreshTgAccounts();
            if (tabViews[0] != null) refreshFiles();
            AppState.addLog("TG: " + (existing == null ? "added" : "updated") + " account folder /" + f + " (api_id " + id + ")");
            if (existing == null) {
                final Config.TgAccount created = acc;
                toast("Account saved — scan the QR with Telegram");
                handler.post(() -> startTelegramQrLogin(created));
            } else if (credsChanged && acc.linked()) {
                toast("Account saved — api credentials changed, re-scan QR if needed");
            } else {
                toast(renamed ? "Account saved — folder renamed to /" + f : "Telegram account saved");
            }
        }));
        dlg.show();
    }

    private void confirmRemoveTgAccount(final Config.TgAccount acc) {
        final String folder = Config.folderNameOf(acc);
        new AlertDialog.Builder(this)
                .setTitle("Remove Telegram account?")
                .setMessage("Folder /" + folder + " (" + acc.label() + ") will be removed from the app and its login session is deleted.\n\nFiles already stored on Telegram are not deleted.")
                .setPositiveButton("Remove", (d, w) -> {
                    cfg = AppState.cfg(this);
                    Config.TgAccount target = cfg.tgAccountById(acc.id);
                    if (target == null) target = acc;
                    cfg.tgAccounts.remove(target);
                    new SecureStore(this).remove(MountRegistry.sessionKey(acc.id));
                    AppState.save(this);
                    MountRegistry.invalidateTelegram(acc.id);
                    notifyRoots();
                    restartServiceIfRunning();
                    String prefix = "/" + folder;
                    if (filesPath.equalsIgnoreCase(prefix) || filesPath.toLowerCase(Locale.ROOT).startsWith((prefix + "/").toLowerCase(Locale.ROOT))) {
                        filesPath = "/";
                    }
                    refreshTgAccounts();
                    if (tab == 1) refreshMounts();
                    if (tabViews[0] != null) refreshFiles();
                    AppState.addLog("TG: removed account folder /" + folder);
                    toast("Telegram account removed");
                })
                .setNegativeButton("Cancel", null).show();
    }

    private static final java.util.regex.Pattern TG_API_ID = java.util.regex.Pattern.compile("\\d{1,10}");
    private static final java.util.regex.Pattern TG_API_HASH = java.util.regex.Pattern.compile("[0-9a-fA-F]{32}");

    private void startTelegramQrLogin(final Config.TgAccount acc) {
        cfg = AppState.cfg(this);
        Config.TgAccount target = cfg.tgAccountById(acc == null ? null : acc.id);
        if (target == null) target = acc;
        if (target == null) { toast("Add a Telegram account first"); return; }
        final Config.TgAccount tgAcc = target;
        final String apiId = tgAcc.apiId == null ? "" : tgAcc.apiId.trim();
        final String apiHash = tgAcc.apiHash == null ? "" : tgAcc.apiHash.trim();
        if (!TG_API_ID.matcher(apiId).matches() || !TG_API_HASH.matcher(apiHash).matches()) {
            toast("Edit this account and enter a valid api_id (digits) and api_hash (32 hex chars) first");
            return;
        }
        cancelTelegramQrLogin();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(16), dp(4), dp(16), dp(4));
        tgQrImage = new ImageView(this);
        int qs = dp(250);
        tgQrImage.setLayoutParams(new LinearLayout.LayoutParams(qs, qs));
        box.addView(tgQrImage);
        tgQrInfo = new TextView(this);
        tgQrInfo.setText("Connecting to Telegram…");
        tgQrInfo.setTextSize(14);
        tgQrInfo.setGravity(Gravity.CENTER_HORIZONTAL);
        tgQrInfo.setPadding(0, dp(8), 0, 0);
        box.addView(tgQrInfo);
        tgQrStatus = new TextView(this);
        tgQrStatus.setTextSize(12);
        tgQrStatus.setTextColor(colTabOff());
        tgQrStatus.setPadding(0, dp(4), 0, 0);
        tgQrStatus.setText("Scan with Telegram: Settings > Devices > Link Desktop Device.\nThe code refreshes automatically when it expires.");
        box.addView(tgQrStatus);
        Button saveQr = smallButton("Save QR image");
        saveQr.setOnClickListener(v -> {
            if (tgQrUrl == null) { toast("QR is not ready yet"); return; }
            saveQrImage(tgQrUrl, "telegram-login-qr");
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        box.addView(saveQr, blp);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        tgDialog = new AlertDialog.Builder(this)
                .setTitle("Telegram login QR \u00B7 " + Config.folderNameOf(tgAcc))
                .setView(sv)
                .setNegativeButton("Close", null)
                .create();
        tgDialog.setOnDismissListener(d -> {
            tgDialog = null;
            tgQrImage = null;
            tgQrInfo = null;
            tgQrStatus = null;
            tgQrUrl = null;
            if (tgLogin != null) { tgLogin.cancel(); tgLogin = null; }
        });
        tgDialog.show();

        tgQrUrl = null;
        TgQrLogin login = new TgQrLogin(apiId, apiHash, new TgQrLogin.Listener() {
            @Override public void onStatus(String text) {
                tgLog("status: " + text);
                handler.post(() -> { if (tgQrInfo != null) tgQrInfo.setText(text); });
            }

            @Override public void onQr(String url, int expires) {
                tgLog("new QR ready");
                handler.post(() -> showTgQr(url));
            }

            @Override public void onScanned() {
                tgLog("QR scanned");
                handler.post(() -> {
                    if (tgQrInfo != null) tgQrInfo.setText("QR scanned — confirm the login in Telegram");
                    if (tgQrStatus != null) tgQrStatus.setText("Waiting for you to confirm this login on your Telegram app…");
                });
            }

            @Override public void onPasswordNeeded(String hint) {
                tgLog("password needed hint=" + hint);
                handler.post(() -> {
                    if (tgQrInfo != null) tgQrInfo.setText("Two-step verification required");
                    promptTgPassword(hint);
                });
            }

            @Override public void onLinked(TgQrLogin.Account account) {
                tgLog(Config.folderNameOf(tgAcc) + ": linked userId=" + account.userId + " username=" + account.username);
                handler.post(() -> onTelegramLinked(account, tgAcc));
            }

            @Override public void onError(String message) {
                tgLog("error: " + message);
                handler.post(() -> showTgError(message));
            }
        }, msg -> tgLog(msg));
        login.setClientInfo(Build.MODEL, "Android " + Build.VERSION.RELEASE, "TeleDrive");
        tgLogin = login;
        login.start();
    }

    private void tgLog(String s) {
        try {
            AppState.addLog("TG: " + s);
            Log.i("TeleDriveTG", s);
        } catch (Exception ignored) {
        }
    }

    private void cancelTelegramQrLogin() {
        if (tgLogin != null) {
            try { tgLogin.cancel(); } catch (Exception ignored) { }
            tgLogin = null;
        }
        if (tgDialog != null) {
            try { tgDialog.dismiss(); } catch (Exception ignored) { }
            tgDialog = null;
        }
    }

    private Bitmap qrBitmap(String payload, int sizePx) {
        int[] px = QrCodec.encode(payload, sizePx);
        return Bitmap.createBitmap(px, sizePx, sizePx, Bitmap.Config.ARGB_8888);
    }

    private void showTgQr(String url) {
        if (tgQrImage == null) return;
        tgQrUrl = url;
        try {
            tgQrImage.setImageBitmap(qrBitmap(url, dp(250)));
        } catch (Exception e) {
            showTgError("Could not render QR: " + msg(e));
            return;
        }
        if (tgQrInfo != null) tgQrInfo.setText("Scan this QR with Telegram");
        if (tgQrStatus != null) tgQrStatus.setText("Telegram > Settings > Devices > Link Desktop Device (or save the image and import it in Telegram).\nThe code refreshes automatically when it expires.");
    }

    private void promptTgPassword(String hint) {
        final EditText pw = edit("", "Telegram 2FA password");
        pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        if (hint != null && !hint.isEmpty()) box.addView(note("Password hint: " + hint));
        box.addView(pw);
        box.addView(note("Your account has two-step verification enabled. The password is used once to finish the QR login and is not stored."));
        new AlertDialog.Builder(this)
                .setTitle("Telegram 2FA password")
                .setView(box)
                .setPositiveButton("Confirm", (d, w) -> {
                    String s = pw.getText().toString();
                    if (tgLogin != null) tgLogin.submitPassword(s);
                })
                .setNegativeButton("Cancel", (d, w) -> cancelTelegramQrLogin())
                .show();
    }

    private void onTelegramLinked(TgQrLogin.Account a, Config.TgAccount acc) {
        if (acc == null) return;
        String folder = Config.folderNameOf(acc);
        cfg = AppState.cfg(this);
        Config.TgAccount target = cfg.tgAccountById(acc.id);
        if (target == null) target = acc;
        try {
            JSONObject o = new JSONObject();
            o.put("userId", a.userId);
            o.put("firstName", a.firstName == null ? "" : a.firstName);
            o.put("lastName", a.lastName == null ? "" : a.lastName);
            o.put("username", a.username == null ? "" : a.username);
            o.put("phone", a.phone == null ? "" : a.phone);
            o.put("dcId", a.dcId);
            o.put("host", a.host == null ? "" : a.host);
            o.put("port", a.port);
            if (a.authKey != null) o.put("authKey", Base64.encodeToString(a.authKey, Base64.NO_WRAP));
            o.put("linkedAt", a.linkedAt);
            new SecureStore(this).save(MountRegistry.sessionKey(target.id), o.toString());
            target.displayName = (a.firstName + " " + a.lastName).trim();
            target.username = a.username == null ? "" : a.username;
            target.phone = a.phone == null ? "" : a.phone;
            target.userId = a.userId;
            target.dcId = a.dcId;
            target.host = a.host == null ? "" : a.host;
            target.port = a.port;
            target.linkedAt = a.linkedAt;
            AppState.save(this);
        } catch (Exception e) {
            AppState.addLog("TG: could not save account " + folder + ": " + msg(e));
        }
        tgQrUrl = null;
        if (tgQrImage != null) tgQrImage.setImageBitmap(null);
        if (tgQrInfo != null) tgQrInfo.setText("Linked: " + a.displayName() + (a.username.isEmpty() ? "" : " (@" + a.username + ")"));
        if (tgQrStatus != null) tgQrStatus.setText("Telegram account \"" + folder + "\" linked and saved (encrypted). You can close this dialog.");
        MountRegistry.invalidateTelegram(target.id);
        refreshTgAccounts();
        notifyRoots();
        restartServiceIfRunning();
        if (tab == 1) refreshMounts();
        if (tabViews[0] != null && tab == 0) refreshFiles();
        AppState.addLog("TG: linked account /" + folder + ": " + a.displayName());
        toast("Telegram account \"" + folder + "\" linked");
    }

    private void showTgError(String message) {
        tgQrUrl = null;
        if (tgQrInfo != null) tgQrInfo.setText("Error: " + message);
        if (tgQrStatus != null) tgQrStatus.setText("Tap Close and try again.");
        AppState.addLog("Telegram QR error: " + message);
    }

    /** Saves a QR code PNG into Pictures/TeleDrive (MediaStore on Android 10+, direct file on older versions). */
    private void saveQrImage(String payload, String namePrefix) {
        String name = namePrefix + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".png";
        try {
            Bitmap bmp = qrBitmap(payload, 720);
            String where;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/TeleDrive");
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IOException("MediaStore insert failed");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new IOException("Cannot open output stream");
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                where = "Pictures/TeleDrive/" + name;
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "TeleDrive");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
                File f = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                where = f.getAbsolutePath();
            }
            toast("QR saved to " + where);
        } catch (Exception e) {
            try {
                File dir = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "TeleDrive");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                Bitmap bmp = qrBitmap(payload, 720);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                toast("QR saved to " + f.getAbsolutePath());
            } catch (Exception e2) {
                toast("Could not save QR: " + msg(e2));
            }
        }
    }

    // ---------- permissions / all-files ----------

    private void requestAllFiles() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
            }
        } catch (Exception e) {
            toast("Cannot open storage access screen: " + msg(e));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (tab == 2) { refreshShare(); }
        if (pendingUpdateApk != null && pendingUpdateApk.exists()) {
            if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                File f = pendingUpdateApk;
                pendingUpdateApk = null;
                installUpdateApk(f);
            }
        }
    }

    // ---------- in-app updates (GitHub releases, install over the current version) ----------

    private void checkForUpdates(final boolean manual) {
        final String current = UpdateChecker.currentVersion(this);
        if (manual) toast("Checking for updates...");
        new Thread(() -> {
            try {
                final UpdateChecker.ReleaseInfo rel = UpdateChecker.fetchLatest();
                final int cmp = UpdateChecker.compareVersions(rel.version, current);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (cmp <= 0) {
                        if (manual) new AlertDialog.Builder(this).setTitle("Up to date")
                                .setMessage("You have the latest version (v" + current + ").")
                                .setPositiveButton("OK", null).show();
                        return;
                    }
                    SharedPreferences sp = getSharedPreferences("teledrive_update", MODE_PRIVATE);
                    if (!manual && rel.version.equals(sp.getString("skipped", ""))) return;
                    final UpdateChecker.Asset apk = UpdateChecker.findApkAsset(rel);
                    if (apk == null) {
                        if (manual) new AlertDialog.Builder(this).setTitle("Update available")
                                .setMessage("Version " + rel.version + " is available, but this release has no Android package.")
                                .setPositiveButton("OK", null).show();
                        return;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("Update available")
                            .setMessage("Version " + rel.version + " is available (you have " + current + ").\n\nDownload and install it over the current version? Your settings and linked accounts stay.")
                            .setPositiveButton("Update", (d, w) -> downloadAndInstallUpdate(rel, apk))
                            .setNeutralButton("Skip this version", (d, w) -> sp.edit().putString("skipped", rel.version).apply())
                            .setNegativeButton("Later", null)
                            .show();
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    if (manual) toast("Could not check for updates: " + msg(e));
                });
            }
        }, "update-check").start();
    }

    private void downloadAndInstallUpdate(UpdateChecker.ReleaseInfo rel, UpdateChecker.Asset apk) {
        final File dest = UpdateFileProvider.apkFile(this);
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setTitle("Downloading update " + rel.version);
        pd.setMessage("Starting...");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            try {
                UpdateChecker.download(apk, dest, (done, total) -> runOnUiThread(() -> {
                    if (!pd.isShowing()) return;
                    if (total > 0) {
                        pd.setProgress((int) Math.min(100, done * 100 / total));
                        pd.setMessage((done / 1048576.0) + " / " + (total / 1048576.0) + " MB");
                    } else pd.setMessage((done / 1048576.0) + " MB");
                }));
                runOnUiThread(() -> {
                    try { pd.dismiss(); } catch (Exception ignored) { }
                    if (isFinishing()) return;
                    installUpdateApk(dest);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    try { pd.dismiss(); } catch (Exception ignored) { }
                    toast("Update download failed: " + msg(e));
                });
            }
        }, "update-download").start();
    }

    private void installUpdateApk(File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingUpdateApk = apk;
            new AlertDialog.Builder(this)
                    .setTitle("Allow app installs")
                    .setMessage("Android needs your permission for TeleDrive to install the update. Enable \"Allow from this source\", then come back and the installer opens.")
                    .setPositiveButton("Open settings", (d, w) -> {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            toast("Open Settings > Apps > Special access > Install unknown apps");
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(UpdateFileProvider.apkUri(), "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("Could not open the installer: " + msg(e));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (tab == 2) refreshShare();
        if (tab == 1) refreshMounts();
    }

    // ---------- activity results ----------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_QR) {
            if (resultCode == RESULT_OK && data != null) {
                String text = data.getStringExtra(QrScannerActivity.EXTRA_TEXT);
                if (text != null) handleQrText(text);
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_SAVE) startDownload(uri);
        else if (requestCode == REQ_OPEN_DOC) startUpload(uri);
    }

    // ---------- helpers ----------

    private void restartServiceIfRunning() {
        if (AppState.serviceRunning) TeleDriveService.restart(this);
    }

    private void notifyRoots() {
        try {
            getContentResolver().notifyChange(DocumentsContract.buildRootsUri(TeleDriveProvider.AUTHORITY), null);
        } catch (Exception ignored) { }
    }

    private void showProgress(String title, boolean cancellable) {
        runOnUiThread(() -> {
            hideProgress();
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(22), dp(10), dp(22), 0);
            progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setIndeterminate(true);
            box.addView(progressBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)));
            progressText = new TextView(this);
            progressText.setText(title);
            progressText.setPadding(0, dp(10), 0, 0);
            box.addView(progressText);
            progressCancelled = false;
            AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(title).setView(box).setCancelable(false);
            if (cancellable) b.setNegativeButton("Cancel", (d, w) -> progressCancelled = true);
            progressDialog = b.create();
            progressDialog.show();
        });
    }

    private void updateProgress(long done, long total) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastProgressAt < 150) return;
        lastProgressAt = now;
        runOnUiThread(() -> {
            if (progressDialog == null || !progressDialog.isShowing()) return;
            if (progressText != null) progressText.setText(formatSize(done) + " transferred");
        });
    }

    private void hideProgress() {
        runOnUiThread(() -> {
            if (progressDialog != null) {
                try { if (progressDialog.isShowing()) progressDialog.dismiss(); } catch (Exception ignored) { }
                progressDialog = null;
            }
        });
    }

    private void fail(String prefix, Exception e) {
        final String m = msg(e);
        runOnUiThread(() -> {
            toast(prefix + ": " + m);
            if (filesStatus != null) filesStatus.setText(prefix + ": " + m);
        });
    }

    // ---------- modern UI helpers ----------

    private GradientDrawable roundedBg(int fill, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private android.graphics.drawable.Drawable rippleOf(android.graphics.drawable.Drawable content) {
        int ripple = ((colAccent() & 0x00FFFFFF) | 0x33000000);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, null);
    }

    private Button smallButton(String text) {
        return pillButton(text, colButtonBg(), colButtonFg(), false, 13, true);
    }

    private Button primaryButton(String text) {
        return pillButton(text, COL_PRIMARY, Color.WHITE, true, 13, false);
    }

    private Button dangerButton(String text) {
        return pillButton(text, colDangerBg(), colDanger(), false, 13, false);
    }

    private Button iconButton(String glyph) {
        Button b = pillButton(glyph, colCard(), colAccent(), true, 17, true);
        b.setPadding(dp(6), dp(4), dp(6), dp(4));
        return b;
    }

    private Button pillButton(String text, int bg, int fg, boolean bold, int sp, boolean stroke) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(sp);
        if (bold) b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        GradientDrawable shape = roundedBg(bg, 12);
        if (stroke) shape.setStroke(dp(1), colBorder());
        b.setBackground(rippleOf(shape));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(42));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        try { b.setStateListAnimator(null); } catch (Exception ignored) { }
        return b;
    }

    private Switch toggleSwitch(boolean checked) {
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        int[][] states = new int[][]{{android.R.attr.state_checked}, {}};
        ColorStateList thumb = new ColorStateList(states, new int[]{colAccent(), dark ? 0xFF6C7B88 : 0xFFC2CCD5});
        ColorStateList track = new ColorStateList(states, new int[]{(colAccent() & 0x00FFFFFF) | 0x66000000, dark ? 0xFF2C3A45 : 0xFFDCE4EA});
        try {
            sw.setThumbTintList(thumb);
            sw.setTrackTintList(track);
        } catch (Exception ignored) { }
        sw.setPadding(0, 0, 0, 0);
        return sw;
    }

    /** Adds a settings row (title + optional subtitle on the left, switch on the right) inside a card. */
    private Switch toggleRow(LinearLayout parent, String title, String subtitle, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(colFg());
        t.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextSize(12);
            s.setTextColor(colSub());
            s.setPadding(0, dp(2), dp(8), 0);
            texts.addView(s);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = toggleSwitch(checked);
        if (listener != null) sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        parent.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sw;
    }

    private void styleCheckBox(CheckBox cb) {
        cb.setTextColor(colFg());
        cb.setTextSize(13);
        try { cb.setButtonTintList(ColorStateList.valueOf(colAccent())); } catch (Exception ignored) { }
    }

    private LinearLayout newCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = roundedBg(colCard(), 16);
        g.setStroke(dp(1), colBorder());
        c.setBackground(g);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        return c;
    }

    private LinearLayout newInnerCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = roundedBg(colInputBg(), 12);
        g.setStroke(dp(1), colBorder());
        c.setBackground(g);
        c.setPadding(dp(12), dp(10), dp(12), dp(10));
        return c;
    }

    private LinearLayout newHighlightCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = roundedBg(colCardTg(), 12);
        g.setStroke(dp(1), colBorder());
        c.setBackground(g);
        c.setPadding(dp(12), dp(10), dp(12), dp(10));
        return c;
    }

    private void addCard(LinearLayout parent, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(v, lp);
    }

    private void addInner(LinearLayout parent, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(v, lp);
    }

    private TextView cardTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(colFg());
        t.setPadding(0, 0, 0, dp(4));
        return t;
    }

    private EditText edit(String value, String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setSingleLine(true);
        e.setTextSize(14);
        e.setTextColor(colFg());
        e.setHintTextColor(colSub());
        GradientDrawable g = roundedBg(colInputBg(), 12);
        g.setStroke(dp(1), colBorder());
        e.setBackground(rippleOf(g));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        return e;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(colLabel());
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private TextView section(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.06f);
        t.setTextColor(colAccent());
        t.setPadding(dp(4), dp(14), dp(4), dp(8));
        return t;
    }

    private TextView note(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(colNote());
        t.setLineSpacing(dp(2), 1f);
        t.setPadding(0, dp(4), 0, dp(8));
        return t;
    }

    private boolean validName(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")) {
            toast("Invalid name");
            return false;
        }
        return true;
    }

    private String lanIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                    if (a.isSiteLocalAddress()) return a.getHostAddress();
                    if (fallback == null) fallback = a.getHostAddress();
                }
            }
            return fallback != null ? fallback : "127.0.0.1";
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private static String msg(Throwable e) {
        return e != null && e.getMessage() != null ? e.getMessage() : String.valueOf(e);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String formatSize(long b) {
        if (b < 0) return "";
        if (b < 1024) return b + " B";
        double k = b / 1024.0;
        if (k < 1024) return String.format(Locale.US, "%.1f KB", k);
        double m = k / 1024.0;
        if (m < 1024) return String.format(Locale.US, "%.1f MB", m);
        return String.format(Locale.US, "%.2f GB", m / 1024.0);
    }

    private static String formatDate(long ms) {
        if (ms <= 0) return "";
        return new SimpleDateFormat("dd MMM yyyy HH:mm", Locale.US).format(new Date(ms));
    }
}
