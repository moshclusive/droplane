package com.moshclusive.droplane;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.util.Linkify;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_FILES = 1001;
    private static final int REQ_MEDIA = 1002;
    private static final int REQ_CHAT_FILE = 1004;
    private static final int REQ_PERM = 1003;
    private static final int REQ_SAVE_DIR_BASE = 1100;
    private static final String[] SAVE_CAT_KEYS = {"videos", "images", "documents", "audio"};

    private static final int COL_BG = Color.parseColor("#F5F8FA");
    private static final int COL_CARD = Color.parseColor("#FFFFFF");
    private static final int COL_ACCENT = Color.parseColor("#0094C6");
    private static final int COL_ACCENT_SOFT = Color.parseColor("#DFF3FB");
    private static final int COL_TEXT = Color.parseColor("#0F172A");
    private static final int COL_MUTED = Color.parseColor("#5B6B78");
    private static final int COL_BORDER = Color.parseColor("#DCE6ED");
    private static final int COL_WARN = Color.parseColor("#D97706");
    private static final int COL_WARN_SOFT = Color.parseColor("#FEF3C7");

    private String activeTab = "send";
    private String lastPublishedPc = "";
    private String chatQuery = "";
    private String chatTypeFilter = "all";
    private String chatLinkFilter = "all";
    private LinearLayout chatFilterBar, chatLinkBar;
    private TextView hdrSub;
    private TextView btnStoragePerm;
    private TextView btnConn;
    private boolean recvSelectMode = false;
    private final java.util.LinkedHashSet<String> recvSelectedPaths = new java.util.LinkedHashSet<>();
    private TextView stopRingBanner;
    private LinearLayout clipLinkBar;
    private TextView clipLinkPreview;
    private String pendingClipBarUrl = "";
    private FrameLayout contentHost;
    private Button navSend, navRecv, navChat, navSettings;
    private ScrollView sendView, recvView, settingsView;
    private LinearLayout sendBody, recvBody, chatFeed, chatPinnedBar, settingsBody;
    private LinearLayout chatView;
    private EditText chatInput, chatSearchInput;
    private MediaRecorder voiceRecorder;
    private File voiceRecordFile;
    private boolean voiceRecording = false;
    private TextView shutdownCardText;
    private TextView dialogShutdownStatus;
    private final Handler uiTicker = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> chatThumbCache = new LruCache<>(24);
    private final ExecutorService imgPool = Executors.newFixedThreadPool(2);
    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            updateCountdownTexts();
            uiTicker.postDelayed(this, 1000);
        }
    };

    private final BroadcastReceiver stateRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (DropLaneService.ACTION_STATE.equals(i.getAction())) {
                refreshUi();
            } else if (DropLaneService.ACTION_TOAST.equals(i.getAction())) {
                String msg = i.getStringExtra("msg");
                if (msg != null) Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        }
    };

    private void ensureServiceStarted() {
        try {
            Intent svc = new Intent(this, DropLaneService.class);
            String savedPc = getSharedPreferences("droplane", MODE_PRIVATE).getString("pc_url", "");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && savedPc != null && !savedPc.trim().isEmpty()) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception ignored) {}
    }

    private String safePcName() {
        String n = DropLaneService.pcName;
        if (n != null) {
            String cleaned = n.replace("\uD83D\uDCBB", "")
                .replaceAll("[\\p{So}\\p{Cs}]+", "")
                .trim();
            if (!cleaned.isEmpty() && !"Searching PC...".equals(cleaned)) {
                return cleaned;
            }
        }
        String u = DropLaneService.pcUrl;
        if (u != null && !u.isEmpty()) {
            try {
                String host = new URL(u).getHost();
                if (host != null && !host.isEmpty()) return host;
            } catch (Exception ignored) {}
        }
        return "PC";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ensureServiceStarted();

        buildRootUi();
        handleIncomingIntent(getIntent());
        refreshUi();
        uiTicker.postDelayed(this::requestBasicPermissions, 350);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (DropLaneService.getInstance() == null) ensureServiceStarted();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        try {
            boolean detectOn = getSharedPreferences("droplane", MODE_PRIVATE).getBoolean("detect_copied_links", true);
            if (!detectOn) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() <= 0) return;
            CharSequence raw = cd.getItemAt(0).coerceToText(this);
            if (raw == null) return;
            String url = DropLaneService.extractFirstUrl(raw.toString());
            if (url == null || url.equals(DropLaneService.lastDetectedClip) || DropLaneService.isOwnClipText(url)) return;
            DropLaneService.lastDetectedClip = url;
            pendingClipBarUrl = url;
            if (clipLinkPreview != null && clipLinkBar != null) {
                clipLinkPreview.setText("Copied link: " + DropLaneService.shortUrlPreview(url));
                clipLinkBar.setVisibility(View.VISIBLE);
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Stop the background service when the app is no longer in use so it does not consume battery
        // or show a persistent notification. Keep it only for user-enabled auto camera sync / active transfers.
        if (!isChangingConfigurations() && !DropLaneService.shouldKeepAlive()) {
            try { stopService(new Intent(this, DropLaneService.class)); } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM) {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) {
                new Thread(s::syncAllSmsMessages).start();
            }
            refreshUi();
            uiTicker.postDelayed(this::maybePromptBatteryOptimizationOnce, 400);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Ensure DropLaneService runs while the app is open so any PC-queued files download automatically
        // even when "Keep Active in Background" is OFF.
        try {
            Intent svc = new Intent(this, DropLaneService.class);
            startService(svc);
        } catch (Exception ignored) {}
        IntentFilter f = new IntentFilter();
        f.addAction(DropLaneService.ACTION_STATE);
        f.addAction(DropLaneService.ACTION_TOAST);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stateRx, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(stateRx, f);
        refreshUi();
        uiTicker.removeCallbacks(tickRunnable);
        uiTicker.postDelayed(tickRunnable, 1000);
    }

    @Override
    protected void onPause() {
        uiTicker.removeCallbacks(tickRunnable);
        try { unregisterReceiver(stateRx); } catch (Exception ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        imgPool.shutdownNow();
        super.onDestroy();
    }

    private void requestBasicPermissions() {
        List<String> req = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.READ_MEDIA_IMAGES);
            }
        }
        if (Build.VERSION.SDK_INT <= 32) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.READ_SMS);
        }
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.READ_CONTACTS);
        }
        if (checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.WRITE_CONTACTS);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERM);
        } else {
            maybePromptBatteryOptimizationOnce();
        }
    }

    private void maybePromptBatteryOptimizationOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        try {
            android.content.SharedPreferences sp = getSharedPreferences("droplane", MODE_PRIVATE);
            if (sp.getBoolean("asked_battery_opt", false)) return;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            sp.edit().putBoolean("asked_battery_opt", true).apply();
            Intent bi = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
            startActivity(bi);
        } catch (Exception ignored) {}
    }

    private boolean hasFullStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void promptStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
                return;
            } catch (Exception ignored) {}
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); } catch (Exception ignored) {}
        } else {
            requestBasicPermissions();
        }
    }

    private void publishDirectShareShortcut(String pcLabel) {
        if (Build.VERSION.SDK_INT < 29 || TextUtils.isEmpty(pcLabel) || pcLabel.equals(lastPublishedPc)) return;
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm == null) return;
            Set<String> cats = new HashSet<>();
            cats.add("com.moshclusive.droplane.SHARE_TARGET");
            Intent i = new Intent(this, MainActivity.class).setAction(Intent.ACTION_SEND);
            ShortcutInfo si = new ShortcutInfo.Builder(this, "pc_direct_target")
                .setShortLabel("Send to " + pcLabel)
                .setLongLabel("Send directly to " + pcLabel)
                .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(i)
                .setLongLived(true)
                .setRank(0)
                .setCategories(cats)
                .build();
            sm.setDynamicShortcuts(Collections.singletonList(si));
            lastPublishedPc = pcLabel;
        } catch (Exception ignored) {}
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String openFile = intent.getStringExtra("open_file");
        String openTab = intent.getStringExtra("open_tab");
        if (openTab != null && !openTab.isEmpty()) {
            switchTab(openTab);
        }
        if (openFile != null && !openFile.isEmpty()) {
            intent.removeExtra("open_file");
            if (openFile.startsWith("content://")) {
                openContentUri(openFile, null);
            } else {
                openLocalFile(new File(openFile));
            }
        }
        String act = intent.getAction();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(act)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
            String subj = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            String txt = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (subj != null && !subj.trim().isEmpty()) {
                String cleanSubj = subj.trim();
                if (txt == null || txt.trim().isEmpty()) {
                    txt = cleanSubj;
                } else if (!txt.contains(cleanSubj)) {
                    txt = cleanSubj + "\n" + txt;
                }
            }
            if ((txt == null || txt.trim().isEmpty()) && uris.isEmpty()) {
                try {
                    ClipData cd = intent.getClipData();
                    if (cd != null && cd.getItemCount() > 0) {
                        CharSequence cs = cd.getItemAt(0).coerceToText(this);
                        if (cs != null && cs.toString().trim().length() > 0) {
                            txt = cs.toString();
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (txt != null && !txt.trim().isEmpty()) {
                DropLaneService svc = DropLaneService.getInstance();
                if (svc != null) {
                    svc.sendChatMessage(txt);
                } else {
                    DropLaneService.savePendingText(this, txt);
                    Toast.makeText(this, "PC offline — saved to send later", Toast.LENGTH_SHORT).show();
                }
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(act)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (!uris.isEmpty()) {
            activeTab = "send";
            List<Uri> safeUris = new ArrayList<>();
            for (Uri u : uris) {
                safeUris.add(persistOrCacheSharedUri(u));
            }
            DropLaneService svc = DropLaneService.getInstance();
            if (svc != null) svc.enqueueUris(safeUris);
            else {
                contentHost.postDelayed(() -> {
                    DropLaneService s2 = DropLaneService.getInstance();
                    if (s2 != null) {
                        s2.enqueueUris(safeUris);
                    } else {
                        for (Uri u : safeUris) DropLaneService.savePendingFileUri(MainActivity.this, u, null);
                        Toast.makeText(MainActivity.this, "PC offline — saved to send later", Toast.LENGTH_SHORT).show();
                        refreshUi();
                    }
                }, 400);
            }
        }
    }

    private Uri persistOrCacheSharedUri(Uri uri) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return uri;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return uri;
        } catch (Exception ignored) {}
        try {
            String name = "shared_" + System.currentTimeMillis();
            long size = -1;
            try (android.database.Cursor c = getContentResolver().query(
                    uri,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (ni >= 0 && !c.isNull(ni)) {
                        String dn = c.getString(ni);
                        if (dn != null && !dn.trim().isEmpty()) name = dn.trim();
                    }
                    int si = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
                }
            } catch (Exception ignored) {}
            if (size > 50L * 1024 * 1024) return uri;
            File dir = new File(getCacheDir(), "outbox");
            if (!dir.exists()) dir.mkdirs();
            String safeName = name.replaceAll("[^A-Za-z0-9._-]", "_");
            File dest = new File(dir, System.currentTimeMillis() + "_" + safeName);
            try (InputStream is = getContentResolver().openInputStream(uri);
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                if (is == null) {
                    dest.delete();
                    return uri;
                }
                byte[] buf = new byte[65536];
                int n;
                long total = 0;
                while ((n = is.read(buf)) > 0) {
                    total += n;
                    if (total > 50L * 1024 * 1024) {
                        fos.close();
                        dest.delete();
                        return uri;
                    }
                    fos.write(buf, 0, n);
                }
                fos.flush();
                return Uri.fromFile(dest);
            }
        } catch (Exception ignored) {
            return uri;
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable roundRect(int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(radiusDp));
        if (stroke != 0) gd.setStroke(dp(1), stroke);
        return gd;
    }

    private GradientDrawable circleRing(int fill, int stroke, int strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(fill);
        if (stroke != 0) gd.setStroke(dp(strokeDp), stroke);
        return gd;
    }

    private void buildRootUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COL_BG);

        // Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(COL_CARD);
        topBar.setPadding(dp(14), dp(12), dp(14), dp(12));

        ImageView ico = new ImageView(this);
        ico.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams icoLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        icoLp.rightMargin = dp(10);
        topBar.addView(ico, icoLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView hdrTitle = new TextView(this);
        hdrTitle.setText("DropLane");
        hdrTitle.setTextColor(COL_TEXT);
        hdrTitle.setTextSize(16.5f);
        hdrTitle.setTypeface(null, Typeface.BOLD);
        hdrSub = new TextView(this);
        hdrSub.setText("Connecting...");
        hdrSub.setTextColor(COL_MUTED);
        hdrSub.setTextSize(12);
        titleCol.addView(hdrTitle);
        titleCol.addView(hdrSub);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnStoragePerm = new TextView(this);
        btnStoragePerm.setText("Allow Files");
        btnStoragePerm.setTextColor(COL_WARN);
        btnStoragePerm.setTextSize(11.5f);
        btnStoragePerm.setTypeface(null, Typeface.BOLD);
        btnStoragePerm.setBackground(roundRect(COL_WARN_SOFT, 0, 16));
        btnStoragePerm.setPadding(dp(10), dp(6), dp(10), dp(6));
        btnStoragePerm.setOnClickListener(v -> promptStorageAccess());
        LinearLayout.LayoutParams permLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        permLp.rightMargin = dp(6);
        topBar.addView(btnStoragePerm, permLp);

        btnConn = new TextView(this);
        btnConn.setText(DropLaneService.connected ? "Switch PC" : "Connect PC");
        btnConn.setTextColor(Color.WHITE);
        btnConn.setTextSize(12);
        btnConn.setTypeface(null, Typeface.BOLD);
        btnConn.setBackground(roundRect(COL_ACCENT, 0, 18));
        btnConn.setPadding(dp(12), dp(7), dp(12), dp(7));
        btnConn.setOnClickListener(v -> showConnectDialog());
        topBar.addView(btnConn);

        root.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Urgent Find My Phone Stop Ringing Banner
        stopRingBanner = new TextView(this);
        stopRingBanner.setText("🔔 Ringing from PC — Tap to Stop");
        stopRingBanner.setTextColor(Color.WHITE);
        stopRingBanner.setTextSize(14);
        stopRingBanner.setTypeface(null, Typeface.BOLD);
        stopRingBanner.setGravity(Gravity.CENTER);
        stopRingBanner.setBackgroundColor(Color.parseColor("#DC2626"));
        stopRingBanner.setPadding(dp(12), dp(10), dp(12), dp(10));
        stopRingBanner.setVisibility(View.GONE);
        stopRingBanner.setOnClickListener(v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.stopFindMyPhone();
        });
        root.addView(stopRingBanner, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Compact Copied-Link Bar (shown when a new URL is detected on app open)
        clipLinkBar = new LinearLayout(this);
        clipLinkBar.setOrientation(LinearLayout.HORIZONTAL);
        clipLinkBar.setGravity(Gravity.CENTER_VERTICAL);
        clipLinkBar.setBackgroundColor(COL_ACCENT_SOFT);
        clipLinkBar.setPadding(dp(12), dp(8), dp(10), dp(8));
        clipLinkBar.setVisibility(View.GONE);

        clipLinkPreview = new TextView(this);
        clipLinkPreview.setTextColor(COL_TEXT);
        clipLinkPreview.setTextSize(12f);
        clipLinkPreview.setTypeface(null, Typeface.BOLD);
        clipLinkPreview.setSingleLine(true);
        clipLinkPreview.setEllipsize(TextUtils.TruncateAt.END);
        clipLinkBar.addView(clipLinkPreview, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView clipSendBtn = new TextView(this);
        clipSendBtn.setText("Send to PC");
        clipSendBtn.setTextColor(Color.WHITE);
        clipSendBtn.setTextSize(11.5f);
        clipSendBtn.setTypeface(null, Typeface.BOLD);
        clipSendBtn.setBackground(roundRect(COL_ACCENT, 0, 12));
        clipSendBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        clipSendBtn.setOnClickListener(v -> {
            String url = pendingClipBarUrl;
            pendingClipBarUrl = "";
            clipLinkBar.setVisibility(View.GONE);
            if (url != null && !url.isEmpty()) {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendChatMessage(url);
                else {
                    DropLaneService.savePendingText(this, url);
                    Toast.makeText(this, "PC offline — saved to send later", Toast.LENGTH_SHORT).show();
                    refreshUi();
                }
            }
        });
        LinearLayout.LayoutParams csbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        csbLp.leftMargin = dp(8);
        clipLinkBar.addView(clipSendBtn, csbLp);

        TextView clipDismissBtn = new TextView(this);
        clipDismissBtn.setText("✕");
        clipDismissBtn.setTextColor(COL_MUTED);
        clipDismissBtn.setTextSize(13f);
        clipDismissBtn.setTypeface(null, Typeface.BOLD);
        clipDismissBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        clipDismissBtn.setOnClickListener(v -> {
            pendingClipBarUrl = "";
            clipLinkBar.setVisibility(View.GONE);
        });
        clipLinkBar.addView(clipDismissBtn);
        root.addView(clipLinkBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View topDiv = new View(this);
        topDiv.setBackgroundColor(COL_BORDER);
        root.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        contentHost = new FrameLayout(this);
        sendView = new ScrollView(this);
        sendView.setFillViewport(true);
        sendBody = new LinearLayout(this);
        sendBody.setOrientation(LinearLayout.VERTICAL);
        sendBody.setPadding(dp(16), dp(16), dp(16), dp(16));
        sendView.addView(sendBody);

        recvView = new ScrollView(this);
        recvView.setFillViewport(true);
        recvBody = new LinearLayout(this);
        recvBody.setOrientation(LinearLayout.VERTICAL);
        recvBody.setGravity(Gravity.CENTER);
        recvBody.setPadding(dp(16), dp(16), dp(16), dp(16));
        recvView.addView(recvBody);

        chatView = buildChatView();
        settingsView = new ScrollView(this);
        settingsView.setFillViewport(true);
        settingsBody = new LinearLayout(this);
        settingsBody.setOrientation(LinearLayout.VERTICAL);
        settingsBody.setPadding(dp(16), dp(16), dp(16), dp(24));
        settingsView.addView(settingsBody);

        contentHost.addView(sendView);
        contentHost.addView(recvView);
        contentHost.addView(chatView);
        contentHost.addView(settingsView);
        root.addView(contentHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View botDiv = new View(this);
        botDiv.setBackgroundColor(COL_BORDER);
        root.addView(botDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(COL_CARD);
        navBar.setPadding(dp(10), dp(8), dp(10), dp(8));

        navSend = makeNavBtn("Send", v -> switchTab("send"));
        navRecv = makeNavBtn("Receive", v -> switchTab("receive"));
        navChat = makeNavBtn("Chat", v -> switchTab("chat"));
        navSettings = makeNavBtn("Settings", v -> switchTab("settings"));
        navBar.addView(navSend, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navRecv, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navChat, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navSettings, new LinearLayout.LayoutParams(0, dp(42), 1f));

        root.addView(navBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    private Button makeNavBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13.5f);
        b.setTypeface(null, Typeface.BOLD);
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        return b;
    }

    private void switchTab(String t) {
        activeTab = t;
        if ("chat".equals(t)) {
            contentHost.postDelayed(() -> {
                if ("chat".equals(activeTab)) {
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null) s.markChatRead();
                }
            }, 1800);
        }
        refreshUi();
    }

    private LinearLayout buildChatView() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout cHead = new LinearLayout(this);
        cHead.setOrientation(LinearLayout.HORIZONTAL);
        cHead.setGravity(Gravity.CENTER_VERTICAL);
        cHead.setBackgroundColor(COL_CARD);
        cHead.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView ct = new TextView(this);
        ct.setText("Chat");
        ct.setTextSize(16);
        ct.setTypeface(null, Typeface.BOLD);
        ct.setTextColor(COL_TEXT);
        cHead.addView(ct, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        chatSearchInput = new EditText(this);
        chatSearchInput.setHint("Search...");
        chatSearchInput.setTextColor(COL_TEXT);
        chatSearchInput.setHintTextColor(COL_MUTED);
        chatSearchInput.setTextSize(12.5f);
        chatSearchInput.setSingleLine(true);
        chatSearchInput.setBackground(roundRect(COL_BG, COL_BORDER, 14));
        chatSearchInput.setPadding(dp(10), dp(4), dp(10), dp(4));
        chatSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                chatQuery = s == null ? "" : s.toString().trim().toLowerCase();
                if ("chat".equals(activeTab)) renderChatTab();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sLp.leftMargin = dp(10);
        sLp.rightMargin = dp(10);
        cHead.addView(chatSearchInput, sLp);

        TextView clr = new TextView(this);
        clr.setText("Delete All Chat");
        clr.setTextColor(Color.parseColor("#ef4444"));
        clr.setTextSize(12.5f);
        clr.setTypeface(null, Typeface.BOLD);
        clr.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                .setTitle("Delete all chat?")
                .setMessage("This will permanently delete all messages and attachments.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete All", (d, w) -> {
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null) s.clearAllChat();
                })
                .show();
        });
        cHead.addView(clr);
        col.addView(cHead);

        chatFilterBar = new LinearLayout(this);
        chatFilterBar.setOrientation(LinearLayout.HORIZONTAL);
        chatFilterBar.setBackgroundColor(COL_CARD);
        chatFilterBar.setPadding(dp(10), dp(4), dp(10), dp(6));
        col.addView(chatFilterBar);

        chatLinkBar = new LinearLayout(this);
        chatLinkBar.setOrientation(LinearLayout.HORIZONTAL);
        chatLinkBar.setBackgroundColor(COL_BG);
        chatLinkBar.setPadding(dp(10), dp(4), dp(10), dp(6));
        chatLinkBar.setVisibility(View.GONE);
        col.addView(chatLinkBar);

        chatPinnedBar = new LinearLayout(this);
        chatPinnedBar.setOrientation(LinearLayout.HORIZONTAL);
        chatPinnedBar.setBackgroundColor(COL_ACCENT_SOFT);
        chatPinnedBar.setPadding(dp(12), dp(6), dp(12), dp(6));
        chatPinnedBar.setVisibility(View.GONE);
        col.addView(chatPinnedBar);

        ScrollView sv = new ScrollView(this);
        chatFeed = new LinearLayout(this);
        chatFeed.setOrientation(LinearLayout.VERTICAL);
        chatFeed.setPadding(dp(12), dp(12), dp(12), dp(12));
        sv.addView(chatFeed);
        col.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout comp = new LinearLayout(this);
        comp.setOrientation(LinearLayout.HORIZONTAL);
        comp.setGravity(Gravity.CENTER_VERTICAL);
        comp.setBackgroundColor(COL_CARD);
        comp.setPadding(dp(10), dp(8), dp(10), dp(8));

        IconBadgeView micBtn = new IconBadgeView(this, "mic", COL_ACCENT, COL_ACCENT_SOFT);
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        micLp.rightMargin = dp(6);
        micBtn.setOnClickListener(v -> toggleVoiceNote());
        comp.addView(micBtn, micLp);

        IconBadgeView attachBtn = new IconBadgeView(this, "attach", COL_ACCENT, COL_ACCENT_SOFT);
        LinearLayout.LayoutParams attLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        attLp.rightMargin = dp(8);
        attachBtn.setOnClickListener(v -> openPicker("*/*", REQ_CHAT_FILE));
        comp.addView(attachBtn, attLp);

        chatInput = new EditText(this);
        chatInput.setHint("Type to send");
        chatInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        chatInput.setMaxLines(5);
        chatInput.setVerticalScrollBarEnabled(true);
        chatInput.setTextColor(COL_TEXT);
        chatInput.setHintTextColor(COL_MUTED);
        chatInput.setTextSize(14);
        chatInput.setBackground(roundRect(COL_BG, COL_BORDER, 20));
        chatInput.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        inLp.rightMargin = dp(8);
        comp.addView(chatInput, inLp);

        Button sendBtn = new Button(this);
        sendBtn.setText("Send");
        sendBtn.setAllCaps(false);
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTypeface(null, Typeface.BOLD);
        sendBtn.setBackground(roundRect(COL_ACCENT, 0, 20));
        sendBtn.setStateListAnimator(null);
        sendBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        sendBtn.setOnClickListener(v -> {
            String msg = chatInput.getText().toString().replace("\r\n", "\n").replace("\r", "\n");
            if (msg.trim().isEmpty()) return;
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.sendChatMessage(msg);
            chatInput.setText("");
        });
        comp.addView(sendBtn);
        col.addView(comp);
        return col;
    }

    private void toggleVoiceNote() {
        if (voiceRecording) {
            stopVoiceNoteAndSend();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM);
            Toast.makeText(this, "Allow microphone, then tap mic again", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            voiceRecordFile = new File(getCacheDir(), "Voice_" + System.currentTimeMillis() + ".m4a");
            MediaRecorder rec = Build.VERSION.SDK_INT >= 31
                ? new MediaRecorder(this)
                : new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioEncodingBitRate(96000);
            rec.setAudioSamplingRate(44100);
            rec.setOutputFile(voiceRecordFile.getAbsolutePath());
            rec.prepare();
            rec.start();
            voiceRecorder = rec;
            voiceRecording = true;
            Toast.makeText(this, "Recording voice note... tap mic to stop & send", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            voiceRecording = false;
            try { if (voiceRecorder != null) voiceRecorder.release(); } catch (Exception ignored) {}
            voiceRecorder = null;
            Toast.makeText(this, "Could not start microphone", Toast.LENGTH_SHORT).show();
        }
    }

    private void stopVoiceNoteAndSend() {
        voiceRecording = false;
        try { if (voiceRecorder != null) voiceRecorder.stop(); } catch (Exception ignored) {}
        try { if (voiceRecorder != null) voiceRecorder.release(); } catch (Exception ignored) {}
        voiceRecorder = null;
        File f = voiceRecordFile;
        voiceRecordFile = null;
        if (f == null || !f.isFile() || f.length() < 200) {
            Toast.makeText(this, "Voice note too short", Toast.LENGTH_SHORT).show();
            if (f != null) f.delete();
            return;
        }
        DropLaneService s = DropLaneService.getInstance();
        if (s == null) {
            Toast.makeText(this, "Reconnecting to PC...", Toast.LENGTH_SHORT).show();
            return;
        }
        s.sendChatVoiceNote(f);
    }

    private void refreshUi() {
        btnStoragePerm.setVisibility(hasFullStorageAccess() ? View.GONE : View.VISIBLE);
        if (btnConn != null) btnConn.setText(DropLaneService.connected ? "Switch PC" : "Connect PC");
        stopRingBanner.setVisibility(DropLaneService.isRinging ? View.VISIBLE : View.GONE);

        if (DropLaneService.connected) {
            String dispPc = safePcName();
            hdrSub.setText("Connected • " + dispPc);
            hdrSub.setTextColor(COL_ACCENT);
            publishDirectShareShortcut(dispPc);
        } else if (DropLaneService.waitingApproval) {
            hdrSub.setText("Approve connection on PC...");
            hdrSub.setTextColor(COL_WARN);
        } else if (!DropLaneService.pcUrl.isEmpty()) {
            hdrSub.setText("Waiting for " + DropLaneService.pcUrl.replace("http://", ""));
            hdrSub.setTextColor(COL_MUTED);
        } else {
            hdrSub.setText("Tap Connect PC to pair");
            hdrSub.setTextColor(COL_MUTED);
        }

        DropLaneService svc = DropLaneService.getInstance();
        boolean hasUnread = svc != null && svc.hasUnreadChat();
        navChat.setText(hasUnread ? "Chat •" : "Chat");

        styleNavBtn(navSend, "send".equals(activeTab));
        styleNavBtn(navRecv, "receive".equals(activeTab));
        styleNavBtn(navChat, "chat".equals(activeTab));
        styleNavBtn(navSettings, "settings".equals(activeTab));

        sendView.setVisibility("send".equals(activeTab) ? View.VISIBLE : View.GONE);
        recvView.setVisibility("receive".equals(activeTab) ? View.VISIBLE : View.GONE);
        chatView.setVisibility("chat".equals(activeTab) ? View.VISIBLE : View.GONE);
        settingsView.setVisibility("settings".equals(activeTab) ? View.VISIBLE : View.GONE);

        if ("send".equals(activeTab)) renderSendTab();
        else if ("receive".equals(activeTab)) renderReceiveTab();
        else if ("settings".equals(activeTab)) renderSettingsTab();
        else renderChatTab();
    }

    private void styleNavBtn(Button b, boolean active) {
        b.setBackground(roundRect(active ? COL_ACCENT_SOFT : Color.TRANSPARENT, 0, 14));
        b.setTextColor(active ? COL_ACCENT : COL_MUTED);
    }

    private void renderSendTab() {
        sendBody.removeAllViews();

        int pendingOutbox = DropLaneService.getPendingOutboxCount(this);
        if (pendingOutbox > 0) {
            LinearLayout outboxBar = new LinearLayout(this);
            outboxBar.setOrientation(LinearLayout.HORIZONTAL);
            outboxBar.setGravity(Gravity.CENTER_VERTICAL);
            outboxBar.setBackground(roundRect(COL_WARN_SOFT, COL_WARN, 14));
            outboxBar.setPadding(dp(12), dp(9), dp(12), dp(9));
            LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            obLp.bottomMargin = dp(10);

            TextView obTxt = new TextView(this);
            obTxt.setText(pendingOutbox + " item(s) waiting for PC");
            obTxt.setTextColor(COL_TEXT);
            obTxt.setTextSize(12.5f);
            obTxt.setTypeface(null, Typeface.BOLD);
            outboxBar.addView(obTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView obBtn = new TextView(this);
            obBtn.setText("Send now");
            obBtn.setTextColor(Color.WHITE);
            obBtn.setTextSize(11.5f);
            obBtn.setTypeface(null, Typeface.BOLD);
            obBtn.setBackground(roundRect(COL_WARN, 0, 12));
            obBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
            obBtn.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) {
                    s.flushOutboxNow();
                    Toast.makeText(this, "Sending queued items...", Toast.LENGTH_SHORT).show();
                } else {
                    ensureServiceStarted();
                    contentHost.postDelayed(() -> {
                        DropLaneService s2 = DropLaneService.getInstance();
                        if (s2 != null) s2.flushOutboxNow();
                    }, 500);
                }
            });
            outboxBar.addView(obBtn);
            sendBody.addView(outboxBar, obLp);
        }

        List<DropLaneService.TransferEntry> items;
        synchronized (DropLaneService.sendList) { items = new ArrayList<>(DropLaneService.sendList); }

        if (!items.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("Sending files");
            t.setTextColor(COL_TEXT);
            t.setTextSize(20);
            t.setTypeface(null, Typeface.BOLD);
            t.setPadding(0, 0, 0, dp(12));
            sendBody.addView(t);

            boolean anyActive = false;
            for (DropLaneService.TransferEntry e : items) {
                if ("active".equals(e.status) || "queued".equals(e.status)) anyActive = true;
                sendBody.addView(makeTransferRow(e, false));
            }

            if (!anyActive) {
                Button doneBtn = new Button(this);
                doneBtn.setText("✓ Done");
                doneBtn.setAllCaps(false);
                doneBtn.setTextColor(Color.WHITE);
                doneBtn.setTextSize(15);
                doneBtn.setTypeface(null, Typeface.BOLD);
                doneBtn.setBackground(roundRect(COL_ACCENT, 0, 14));
                doneBtn.setStateListAnimator(null);
                doneBtn.setOnClickListener(v -> {
                    DropLaneService.sendList.clear();
                    refreshUi();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
                lp.topMargin = dp(10);
                sendBody.addView(doneBtn, lp);
            }
            return;
        }

        // Hero Connection Banner Card
        boolean isRemote = DropLaneService.pcUrl != null && DropLaneService.pcUrl.toLowerCase().startsWith("https://");
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.HORIZONTAL);
        heroCard.setGravity(Gravity.CENTER_VERTICAL);
        heroCard.setBackground(roundRect(DropLaneService.connected ? COL_ACCENT : Color.parseColor("#334155"), 0, 18));
        heroCard.setPadding(dp(16), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.bottomMargin = dp(12);

        LinearLayout heroCol = new LinearLayout(this);
        heroCol.setOrientation(LinearLayout.VERTICAL);
        TextView heroTop = new TextView(this);
        heroTop.setText(DropLaneService.connected ? safePcName() : (DropLaneService.pcUrl.isEmpty() ? "Link your PC" : "Reconnecting..."));
        heroTop.setTextColor(Color.WHITE);
        heroTop.setTextSize(17);
        heroTop.setTypeface(null, Typeface.BOLD);
        heroCol.addView(heroTop);

        TextView heroSub = new TextView(this);
        heroSub.setText(DropLaneService.connected
            ? (isRemote ? "Internet Tunnel • Encrypted" : "Local Wi-Fi • Fast direct link")
            : "Tap Connect to enter LAN IP or Invite Link");
        heroSub.setTextColor(Color.parseColor("#E0F2FE"));
        heroSub.setTextSize(11.5f);
        heroCol.addView(heroSub);
        heroCard.addView(heroCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView heroChip = new TextView(this);
        heroChip.setText(DropLaneService.connected ? (isRemote ? "REMOTE" : "LAN") : "CONNECT");
        heroChip.setTextColor(DropLaneService.connected ? COL_ACCENT : Color.WHITE);
        heroChip.setTextSize(11);
        heroChip.setTypeface(null, Typeface.BOLD);
        heroChip.setBackground(roundRect(DropLaneService.connected ? Color.WHITE : Color.parseColor("#0EA5E9"), 0, 14));
        heroChip.setPadding(dp(10), dp(5), dp(10), dp(5));
        heroCard.addView(heroChip);
        heroCard.setOnClickListener(v -> showConnectDialog());
        sendBody.addView(heroCard, heroLp);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(COL_CARD, COL_BORDER, 18));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView ct = new TextView(this);
        ct.setText("Quick Share");
        ct.setTextColor(COL_TEXT);
        ct.setTextSize(16.5f);
        ct.setTypeface(null, Typeface.BOLD);
        card.addView(ct);

        TextView sub = new TextView(this);
        sub.setText("Instant resumable transfer to your PC");
        sub.setTextColor(COL_MUTED);
        sub.setTextSize(11.5f);
        sub.setPadding(0, dp(2), 0, dp(12));
        card.addView(sub);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(makePrettyTile("files", "Files", "All file types", "#0094C6", "#DFF3FB", v -> openPicker("*/*", REQ_FILES)), tileLp(true));
        row1.addView(makePrettyTile("media", "Media", "Photos & videos", "#0D9488", "#CCFBF1", v -> openPicker("image/* video/*", REQ_MEDIA)), tileLp(false));
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(10);
        row2.addView(makePrettyTile("text", "Quick Text", "Send to chat", "#4F46E5", "#E0E7FF", v -> showQuickTextDialog()), tileLp(true));
        row2.addView(makePrettyTile("clip", "Paste Clip", "From clipboard", "#0284C7", "#E0F2FE", v -> pasteToPc()), tileLp(false));
        card.addView(row2, r2Lp);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r3Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3Lp.topMargin = dp(10);
        boolean spkOn = DropLaneService.pcSpeakerOnPhone;
        row3.addView(makePrettyTile("speaker", "PC Audio", spkOn ? "ON • Tap to stop" : "Listen on phone", spkOn ? "#FFFFFF" : "#0094C6", spkOn ? "#0094C6" : "#DFF5FC", v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.togglePcSpeakerOnPhone();
        }), tileLp(true));
        row3.addView(makePrettyTile("power", "PC Controls", formatPowerTileSub(), "#D97706", "#FEF3C7", v -> showPowerDialog()), tileLp(false));
        card.addView(row3, r3Lp);

        sendBody.addView(card);

        // Live PC Audio Streaming Bar & Controls (ONLY visible when PC Audio is active)
        if (DropLaneService.pcSpeakerOnPhone) {
            LinearLayout audioBar = new LinearLayout(this);
            audioBar.setOrientation(LinearLayout.HORIZONTAL);
            audioBar.setGravity(Gravity.CENTER_VERTICAL);
            audioBar.setBackground(roundRect(COL_ACCENT_SOFT, COL_ACCENT, 14));
            audioBar.setPadding(dp(12), dp(9), dp(12), dp(9));
            LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            abLp.topMargin = dp(10);

            String[] modeNames = {"Low Latency", "Smooth", "Ultra Smooth"};
            TextView abTxt = new TextView(this);
            abTxt.setText("● Audio Live • " + modeNames[Math.max(0, Math.min(2, DropLaneService.audioBufferMode))]);
            abTxt.setTextColor(COL_ACCENT);
            abTxt.setTextSize(12.5f);
            abTxt.setTypeface(null, Typeface.BOLD);
            audioBar.addView(abTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView modeBtn = new TextView(this);
            modeBtn.setText("Buffer");
            modeBtn.setTextColor(COL_TEXT);
            modeBtn.setTextSize(11.5f);
            modeBtn.setTypeface(null, Typeface.BOLD);
            modeBtn.setBackground(roundRect(COL_CARD, COL_BORDER, 12));
            modeBtn.setPadding(dp(9), dp(4), dp(9), dp(4));
            modeBtn.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) {
                    int next = (DropLaneService.audioBufferMode + 1) % 3;
                    s.setAudioBufferMode(next);
                    Toast.makeText(this, "Audio buffer: " + modeNames[next] + " (reconnects)", Toast.LENGTH_SHORT).show();
                    s.stopPcSpeaker();
                    s.togglePcSpeakerOnPhone();
                }
            });
            LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mbLp.rightMargin = dp(6);
            audioBar.addView(modeBtn, mbLp);

            TextView stopAud = new TextView(this);
            stopAud.setText("Stop");
            stopAud.setTextColor(Color.WHITE);
            stopAud.setTextSize(11.5f);
            stopAud.setTypeface(null, Typeface.BOLD);
            stopAud.setBackground(roundRect(Color.parseColor("#DC2626"), 0, 12));
            stopAud.setPadding(dp(10), dp(4), dp(10), dp(4));
            stopAud.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.stopPcSpeaker();
            });
            audioBar.addView(stopAud);
            sendBody.addView(audioBar, abLp);

            // PC Audio Controls Card (shown only while PC Audio is active)
            LinearLayout mediaCard = new LinearLayout(this);
            mediaCard.setOrientation(LinearLayout.VERTICAL);
            mediaCard.setBackground(roundRect(COL_CARD, COL_BORDER, 18));
            mediaCard.setPadding(dp(14), dp(14), dp(14), dp(14));
            LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mcLp.topMargin = dp(10);

            TextView mTitle = new TextView(this);
            mTitle.setText("PC Audio Controls");
            mTitle.setTextColor(COL_TEXT);
            mTitle.setTextSize(15);
            mTitle.setTypeface(null, Typeface.BOLD);
            mediaCard.addView(mTitle);

            TextView mSub = new TextView(this);
            mSub.setText("Playback controls & sound volume on this phone");
            mSub.setTextColor(COL_MUTED);
            mSub.setTextSize(11.5f);
            mSub.setPadding(0, dp(2), 0, dp(10));
            mediaCard.addView(mSub);

            mediaCard.addView(makeMediaBtnRow(new String[][]{
                {"⏮ Prev", "prev", "soft"},
                {"⏯ Play / Pause", "play_pause", "primary"},
                {"Next ⏭", "next", "soft"}
            }));
            LinearLayout.LayoutParams mr2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mr2Lp.topMargin = dp(7);
            mediaCard.addView(makeMediaBtnRow(new String[][]{
                {"⏪ −10s", "rewind_10", "soft"},
                {"⏹ Stop", "stop", "soft"},
                {"+10s ⏩", "forward_10", "soft"}
            }), mr2Lp);

            // Local Phone Audio Volume Slider (controls how loud/soft streamed audio plays on this phone)
            LinearLayout volWrap = new LinearLayout(this);
            volWrap.setOrientation(LinearLayout.VERTICAL);
            volWrap.setBackground(roundRect(COL_BG, COL_BORDER, 12));
            volWrap.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams vrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vrLp.topMargin = dp(10);

            TextView volLabel = new TextView(this);
            volLabel.setText("Phone Audio Volume");
            volLabel.setTextSize(11.5f);
            volLabel.setTypeface(null, Typeface.BOLD);
            volLabel.setTextColor(COL_MUTED);
            volLabel.setPadding(dp(4), 0, 0, dp(2));
            volWrap.addView(volLabel);

            LinearLayout volRow = new LinearLayout(this);
            volRow.setOrientation(LinearLayout.HORIZONTAL);
            volRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView volMuteBtn = new TextView(this);
            volMuteBtn.setText(DropLaneService.phoneAudioMuted ? "🔇" : "🔊");
            volMuteBtn.setTextSize(16);
            volMuteBtn.setPadding(dp(4), 0, dp(6), 0);
            volMuteBtn.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.setPhoneAudioVolume(DropLaneService.phoneAudioVolPct, !DropLaneService.phoneAudioMuted);
            });
            volRow.addView(volMuteBtn);

            final TextView volPctTxt = new TextView(this);
            volPctTxt.setText(DropLaneService.phoneAudioMuted ? "Mute" : (DropLaneService.phoneAudioVolPct + "%"));
            volPctTxt.setTextSize(11.5f);
            volPctTxt.setTypeface(null, Typeface.BOLD);
            volPctTxt.setTextColor(COL_ACCENT);
            volPctTxt.setMinWidth(dp(42));
            volPctTxt.setGravity(Gravity.END);

            SeekBar volSeek = new SeekBar(this);
            volSeek.setMax(100);
            volSeek.setProgress(Math.max(0, Math.min(100, DropLaneService.phoneAudioVolPct)));
            volSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    if (fromUser) {
                        volPctTxt.setText(progress + "%");
                        DropLaneService s = DropLaneService.getInstance();
                        if (s != null) s.setPhoneAudioVolume(progress, false);
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar sb) {}
                @Override public void onStopTrackingTouch(SeekBar sb) {
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null) s.setPhoneAudioVolume(sb.getProgress(), false);
                }
            });
            volRow.addView(volSeek, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            volRow.addView(volPctTxt);
            volWrap.addView(volRow);
            mediaCard.addView(volWrap, vrLp);

            sendBody.addView(mediaCard, mcLp);
        }

        // Live Auto-Shutdown status banner when active
        long shutRem = DropLaneService.shutdownAtMs - System.currentTimeMillis();
        if (shutRem > 0) {
            LinearLayout shutRow = new LinearLayout(this);
            shutRow.setOrientation(LinearLayout.HORIZONTAL);
            shutRow.setGravity(Gravity.CENTER_VERTICAL);
            shutRow.setBackground(roundRect(COL_WARN_SOFT, COL_WARN, 14));
            shutRow.setPadding(dp(14), dp(10), dp(14), dp(10));
            LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            shLp.topMargin = dp(10);

            shutdownCardText = new TextView(this);
            shutdownCardText.setText("Auto-Shutdown ON • " + fmtCountdown(shutRem));
            shutdownCardText.setTextColor(COL_TEXT);
            shutdownCardText.setTextSize(13);
            shutdownCardText.setTypeface(null, Typeface.BOLD);
            shutRow.addView(shutdownCardText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView cancelChip = new TextView(this);
            cancelChip.setText("Cancel");
            cancelChip.setTextColor(COL_WARN);
            cancelChip.setTextSize(13);
            cancelChip.setTypeface(null, Typeface.BOLD);
            cancelChip.setPadding(dp(10), dp(4), dp(4), dp(4));
            cancelChip.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendPowerAction("cancel_shutdown", 0);
            });
            shutRow.addView(cancelChip);
            shutRow.setOnClickListener(v -> showPowerDialog());
            sendBody.addView(shutRow, shLp);
        } else {
            shutdownCardText = null;
        }
    }

    private LinearLayout.LayoutParams tileLp(boolean left) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (left) lp.rightMargin = dp(10);
        return lp;
    }

    private View makePrettyTile(String iconType, String title, String sub, String fgHex, String bgHex, View.OnClickListener l) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundRect(COL_BG, COL_BORDER, 15));
        box.setPadding(dp(12), dp(12), dp(12), dp(12));
        box.setOnClickListener(l);

        IconBadgeView badge = new IconBadgeView(this, iconType, Color.parseColor(fgHex), Color.parseColor(bgHex));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        bLp.bottomMargin = dp(6);
        box.addView(badge, bLp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COL_TEXT);
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        box.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(COL_MUTED);
        s.setTextSize(11);
        box.addView(s);
        return box;
    }

    private LinearLayout makeMediaBtnRow(String[][] specs) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < specs.length; i++) {
            final String label = specs[i][0];
            final String action = specs[i][1];
            final boolean isPrimary = "primary".equals(specs[i][2]);
            Button b = new Button(this);
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(12);
            b.setTypeface(null, Typeface.BOLD);
            b.setStateListAnimator(null);
            b.setBackground(roundRect(isPrimary ? COL_ACCENT : COL_BG, isPrimary ? 0 : COL_BORDER, 12));
            b.setTextColor(isPrimary ? Color.WHITE : COL_TEXT);
            b.setPadding(dp(6), dp(4), dp(6), dp(4));
            b.setOnClickListener(v -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendMediaAction(action);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
            if (i < specs.length - 1) lp.rightMargin = dp(6);
            row.addView(b, lp);
        }
        return row;
    }

    private View makePrefRow(String title, String subtitle, String chipText, boolean active, View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        row.setOnClickListener(listener);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COL_TEXT);
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        texts.addView(t);

        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextColor(COL_MUTED);
        sub.setTextSize(11.5f);
        sub.setPadding(0, dp(2), dp(8), 0);
        texts.addView(sub);

        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chip = new TextView(this);
        chip.setText(chipText);
        chip.setTextSize(11.5f);
        chip.setTypeface(null, Typeface.BOLD);
        chip.setTextColor(active ? Color.WHITE : COL_MUTED);
        chip.setBackground(roundRect(active ? COL_ACCENT : COL_BG, active ? 0 : COL_BORDER, 16));
        chip.setPadding(dp(12), dp(5), dp(12), dp(5));
        row.addView(chip);
        return row;
    }

    private View makeDivider() {
        View d = new View(this);
        d.setBackgroundColor(COL_BORDER);
        return d;
    }

    private String formatPowerTileSub() {
        long rem = DropLaneService.shutdownAtMs - System.currentTimeMillis();
        return rem > 0 ? ("Timer ON • " + fmtCountdown(rem)) : "Power & shortcuts";
    }

    private static String fmtCountdown(long remMs) {
        if (remMs <= 0) return "00:00";
        long sec = (remMs + 999) / 1000;
        long m = sec / 60;
        long s = sec % 60;
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private void updateCountdownTexts() {
        long rem = DropLaneService.shutdownAtMs - System.currentTimeMillis();
        if (shutdownCardText != null) {
            if (rem > 0) shutdownCardText.setText("Auto-Shutdown ON • " + fmtCountdown(rem));
            else {
                DropLaneService.shutdownAtMs = 0;
                renderSendTab();
            }
        }
        if (dialogShutdownStatus != null) {
            dialogShutdownStatus.setText(rem > 0 ? ("Auto-Shutdown ON • " + fmtCountdown(rem)) : "Auto-Shutdown OFF");
        }
    }

    private void renderReceiveTab() {
        recvBody.removeAllViews();
        boolean paused = DropLaneService.pausedReceive;

        List<DropLaneService.TransferEntry> activeOnly = new ArrayList<>();
        synchronized (DropLaneService.recvList) {
            activeOnly.addAll(DropLaneService.recvList);
        }

        if (!activeOnly.isEmpty()) {
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setGravity(Gravity.TOP);

            TextView rt = new TextView(this);
            rt.setText("Receiving files");
            rt.setTextColor(COL_TEXT);
            rt.setTextSize(20);
            rt.setTypeface(null, Typeface.BOLD);
            rt.setPadding(0, 0, 0, dp(10));
            wrap.addView(rt);

            boolean anyActive = false;
            for (DropLaneService.TransferEntry e : activeOnly) {
                if ("active".equals(e.status)) anyActive = true;
                wrap.addView(makeTransferRow(e, true));
            }
            if (!anyActive) {
                Button doneBtn = new Button(this);
                doneBtn.setText("✓ Done");
                doneBtn.setAllCaps(false);
                doneBtn.setTextColor(Color.WHITE);
                doneBtn.setTextSize(15);
                doneBtn.setTypeface(null, Typeface.BOLD);
                doneBtn.setBackground(roundRect(COL_ACCENT, 0, 14));
                doneBtn.setStateListAnimator(null);
                doneBtn.setOnClickListener(v -> {
                    DropLaneService.recvList.clear();
                    refreshUi();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
                lp.topMargin = dp(10);
                wrap.addView(doneBtn, lp);
            }
            recvBody.setGravity(Gravity.TOP);
            recvBody.addView(wrap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return;
        }

        recvBody.setGravity(Gravity.TOP);
        recvBody.setBackgroundColor(Color.TRANSPARENT);

        // 1. Clean Hero Status Card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setBackground(roundRect(COL_CARD, COL_BORDER, 20));
        hero.setPadding(dp(18), dp(22), dp(18), dp(20));

        FrameLayout outerRing = new FrameLayout(this);
        outerRing.setBackground(circleRing(
            paused ? Color.parseColor("#E5E7EB") : COL_ACCENT_SOFT,
            paused ? Color.parseColor("#CBD5E1") : Color.parseColor("#7DD3FC"),
            2
        ));
        ImageView ico = new ImageView(this);
        ico.setImageResource(R.mipmap.ic_launcher);
        if (paused) ico.setAlpha(0.45f);
        outerRing.addView(ico, new FrameLayout.LayoutParams(dp(50), dp(50), Gravity.CENTER));
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(92), dp(92));
        ringLp.bottomMargin = dp(12);
        hero.addView(outerRing, ringLp);

        TextView nm = new TextView(this);
        nm.setText(DropLaneService.deviceName);
        nm.setTextColor(paused ? Color.parseColor("#6B7280") : COL_TEXT);
        nm.setTextSize(20);
        nm.setTypeface(null, Typeface.BOLD);
        nm.setGravity(Gravity.CENTER);
        nm.setOnClickListener(v -> showRenameDialog());
        hero.addView(nm);

        TextView statusBadge = new TextView(this);
        statusBadge.setText(paused ? "Paused • Incoming blocked" : "Ready to receive • Downloads/DropLane");
        statusBadge.setTextColor(paused ? Color.parseColor("#6B7280") : COL_ACCENT);
        statusBadge.setTextSize(11.5f);
        statusBadge.setTypeface(null, Typeface.BOLD);
        statusBadge.setBackground(roundRect(paused ? Color.parseColor("#F1F5F9") : COL_ACCENT_SOFT, 0, 14));
        statusBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(6);
        sbLp.bottomMargin = dp(14);
        hero.addView(statusBadge, sbLp);

        Button pauseBtn = new Button(this);
        pauseBtn.setText(paused ? "▸ Resume Receiving" : "❚❚ Pause Receiving");
        pauseBtn.setAllCaps(false);
        pauseBtn.setTextSize(13.5f);
        pauseBtn.setTypeface(null, Typeface.BOLD);
        pauseBtn.setStateListAnimator(null);
        pauseBtn.setBackground(roundRect(paused ? COL_ACCENT : COL_BG, paused ? 0 : COL_BORDER, 20));
        pauseBtn.setTextColor(paused ? Color.WHITE : COL_TEXT);
        pauseBtn.setPadding(dp(22), dp(6), dp(22), dp(6));
        pauseBtn.setOnClickListener(v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setPausedReceive(!DropLaneService.pausedReceive);
        });
        hero.addView(pauseBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));
        recvBody.addView(hero, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Saved Files Card (Preferences & Privacy moved to Settings tab)
        LinearLayout folderCard = new LinearLayout(this);
        folderCard.setOrientation(LinearLayout.VERTICAL);
        folderCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fcLp.topMargin = dp(12);
        folderCard.addView(makePrefRow("Received Folder", "Open Downloads / DropLane on phone", "Open", true, v ->
            openFolder(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane"))
        ));
        recvBody.addView(folderCard, fcLp);

        // 4. Recent Received Files (tap to open, long-press to multi-select & send to PC)
        List<DropLaneService.TransferEntry> recents;
        synchronized (DropLaneService.recentReceived) { recents = new ArrayList<>(DropLaneService.recentReceived); }
        if (!recents.isEmpty()) {
            TextView recHead = new TextView(this);
            recHead.setText("RECENTLY RECEIVED  •  Long-press to multi-select");
            recHead.setTextColor(COL_MUTED);
            recHead.setTextSize(11);
            recHead.setTypeface(null, Typeface.BOLD);
            recHead.setPadding(dp(4), dp(16), 0, dp(6));
            recvBody.addView(recHead);

            if (recvSelectMode) {
                LinearLayout selBar = new LinearLayout(this);
                selBar.setOrientation(LinearLayout.HORIZONTAL);
                selBar.setGravity(Gravity.CENTER_VERTICAL);
                selBar.setBackground(roundRect(COL_ACCENT_SOFT, COL_ACCENT, 12));
                selBar.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams selBarLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                selBarLp.bottomMargin = dp(8);

                TextView selCount = new TextView(this);
                selCount.setText(recvSelectedPaths.size() + " selected");
                selCount.setTextColor(COL_ACCENT);
                selCount.setTextSize(12.5f);
                selCount.setTypeface(null, Typeface.BOLD);
                selBar.addView(selCount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView btnAll = new TextView(this);
                boolean allSel = true;
                for (DropLaneService.TransferEntry re : recents) {
                    if (re.localPath != null && !recvSelectedPaths.contains(re.localPath)) { allSel = false; break; }
                }
                btnAll.setText(allSel ? "None" : "Select All");
                btnAll.setTextColor(COL_ACCENT);
                btnAll.setTextSize(12f);
                btnAll.setTypeface(null, Typeface.BOLD);
                btnAll.setPadding(dp(8), dp(4), dp(8), dp(4));
                final boolean doClear = allSel;
                btnAll.setOnClickListener(v -> {
                    if (doClear) recvSelectedPaths.clear();
                    else for (DropLaneService.TransferEntry re : recents) if (re.localPath != null) recvSelectedPaths.add(re.localPath);
                    renderReceiveTab();
                });
                selBar.addView(btnAll);

                TextView btnSend = new TextView(this);
                btnSend.setText("Send Selected");
                btnSend.setTextColor(Color.WHITE);
                btnSend.setTextSize(12f);
                btnSend.setTypeface(null, Typeface.BOLD);
                btnSend.setBackground(roundRect(COL_ACCENT, 0, 10));
                btnSend.setPadding(dp(10), dp(5), dp(10), dp(5));
                btnSend.setOnClickListener(v -> {
                    List<Uri> uris = new ArrayList<>();
                    for (String lp : recvSelectedPaths) {
                        try {
                            if (lp.startsWith("content://")) uris.add(Uri.parse(lp));
                            else {
                                File f = new File(lp);
                                if (f.exists()) uris.add(DropLaneFileProvider.uriForFile(f));
                            }
                        } catch (Exception ignored) {}
                    }
                    recvSelectMode = false;
                    recvSelectedPaths.clear();
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null && !uris.isEmpty()) {
                        s.enqueueUris(uris);
                        Toast.makeText(this, "Queued " + uris.size() + " file(s) to send", Toast.LENGTH_SHORT).show();
                        switchTab("send");
                    } else {
                        renderReceiveTab();
                    }
                });
                selBar.addView(btnSend);

                TextView btnCancel = new TextView(this);
                btnCancel.setText("Cancel");
                btnCancel.setTextColor(COL_MUTED);
                btnCancel.setTextSize(12f);
                btnCancel.setTypeface(null, Typeface.BOLD);
                btnCancel.setPadding(dp(8), dp(4), dp(4), dp(4));
                btnCancel.setOnClickListener(v -> {
                    recvSelectMode = false;
                    recvSelectedPaths.clear();
                    renderReceiveTab();
                });
                selBar.addView(btnCancel);
                recvBody.addView(selBar, selBarLp);
            }

            for (DropLaneService.TransferEntry e : recents) {
                recvBody.addView(makeTransferRow(e, true));
            }
        }
    }

    private void renderSettingsTab() {
        settingsBody.removeAllViews();
        android.content.SharedPreferences sp = getSharedPreferences("droplane", MODE_PRIVATE);

        TextView pageTitle = new TextView(this);
        pageTitle.setText("Settings");
        pageTitle.setTextColor(COL_TEXT);
        pageTitle.setTextSize(20);
        pageTitle.setTypeface(null, Typeface.BOLD);
        pageTitle.setPadding(dp(4), 0, 0, dp(2));
        settingsBody.addView(pageTitle);

        // 1. Phone Identity & Privacy Card
        TextView idHead = new TextView(this);
        idHead.setText("IDENTITY & PRIVACY");
        idHead.setTextColor(COL_MUTED);
        idHead.setTextSize(11);
        idHead.setTypeface(null, Typeface.BOLD);
        idHead.setPadding(dp(4), dp(14), 0, dp(6));
        settingsBody.addView(idHead);

        LinearLayout privCard = new LinearLayout(this);
        privCard.setOrientation(LinearLayout.VERTICAL);
        privCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));

        LinearLayout nameBox = new LinearLayout(this);
        nameBox.setOrientation(LinearLayout.VERTICAL);
        nameBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView nameLbl = new TextView(this);
        nameLbl.setText("Phone Name");
        nameLbl.setTextColor(COL_TEXT);
        nameLbl.setTextSize(13.5f);
        nameLbl.setTypeface(null, Typeface.BOLD);
        nameBox.addView(nameLbl);

        TextView nameDesc = new TextView(this);
        nameDesc.setText("Shown on your PC for transfers, chat & controls");
        nameDesc.setTextColor(COL_MUTED);
        nameDesc.setTextSize(11.5f);
        nameDesc.setPadding(0, dp(1), 0, dp(8));
        nameBox.addView(nameDesc);

        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText nameEd = new EditText(this);
        String curName = DropLaneService.deviceName;
        if (curName == null || curName.trim().isEmpty()) {
            curName = sp.getString("device_name", Build.MODEL != null ? Build.MODEL : "Android Phone");
        }
        nameEd.setText(curName);
        nameEd.setHint("Phone Name");
        nameEd.setTextColor(COL_TEXT);
        nameEd.setHintTextColor(COL_MUTED);
        nameEd.setTextSize(13.5f);
        nameEd.setSingleLine(true);
        nameEd.setBackground(roundRect(COL_BG, COL_BORDER, 10));
        nameEd.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams neLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        neLp.rightMargin = dp(8);
        nameRow.addView(nameEd, neLp);

        TextView saveNameBtn = new TextView(this);
        saveNameBtn.setText("Save");
        saveNameBtn.setTextColor(Color.WHITE);
        saveNameBtn.setTextSize(12.5f);
        saveNameBtn.setTypeface(null, Typeface.BOLD);
        saveNameBtn.setBackground(roundRect(COL_ACCENT, 0, 10));
        saveNameBtn.setPadding(dp(16), dp(9), dp(16), dp(9));
        saveNameBtn.setOnClickListener(v -> {
            String nextName = nameEd.getText().toString().trim();
            if (nextName.isEmpty()) {
                Toast.makeText(this, "Enter a phone name", Toast.LENGTH_SHORT).show();
                return;
            }
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) {
                s.setDeviceName(nextName);
            } else {
                sp.edit().putString("device_name", nextName).apply();
                DropLaneService.deviceName = nextName;
            }
            Toast.makeText(this, "Phone name saved", Toast.LENGTH_SHORT).show();
        });
        nameRow.addView(saveNameBtn);
        nameBox.addView(nameRow);
        privCard.addView(nameBox);
        privCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean browseOn = sp.getBoolean("allow_browse_files", true);
        privCard.addView(makePrefRow("Allow PC to Browse & Copy Files", "Let paired PC view and copy phone storage files", browseOn ? "ON" : "OFF", browseOn, v -> {
            boolean next = !sp.getBoolean("allow_browse_files", true);
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAllowBrowseFiles(next);
            else { sp.edit().putBoolean("allow_browse_files", next).apply(); DropLaneService.allowBrowseFiles = next; }
            renderSettingsTab();
        }));
        privCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean smsAllowOn = sp.getBoolean("allow_sms_to_pc", true);
        privCard.addView(makePrefRow("Allow SMS & OTP to PC", "Sync incoming SMS and OTP codes to your PC", smsAllowOn ? "ON" : "OFF", smsAllowOn, v -> {
            boolean next = !sp.getBoolean("allow_sms_to_pc", true);
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAllowSmsToPc(next);
            else { sp.edit().putBoolean("allow_sms_to_pc", next).apply(); DropLaneService.allowSmsToPc = next; }
            renderSettingsTab();
        }));
        privCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean notifAllowOn = sp.getBoolean("allow_notifs_to_pc", true);
        privCard.addView(makePrefRow("Allow App Notifications to PC", "Forward app notification alerts to your PC", notifAllowOn ? "ON" : "OFF", notifAllowOn, v -> {
            boolean next = !sp.getBoolean("allow_notifs_to_pc", true);
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAllowNotifsToPc(next);
            else { sp.edit().putBoolean("allow_notifs_to_pc", next).apply(); DropLaneService.allowNotifsToPc = next; }
            renderSettingsTab();
        }));
        privCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean contactsAllowOn = sp.getBoolean("allow_contacts_sync", true);
        privCard.addView(makePrefRow("Allow Contacts Backup & Import", "Let PC export or import phone contacts CSV", contactsAllowOn ? "ON" : "OFF", contactsAllowOn, v -> {
            boolean next = !sp.getBoolean("allow_contacts_sync", true);
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAllowContactsSync(next);
            else { sp.edit().putBoolean("allow_contacts_sync", next).apply(); DropLaneService.allowContactsSync = next; }
            renderSettingsTab();
        }));
        settingsBody.addView(privCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Preferences Card
        TextView prefHead = new TextView(this);
        prefHead.setText("PREFERENCES");
        prefHead.setTextColor(COL_MUTED);
        prefHead.setTextSize(11);
        prefHead.setTypeface(null, Typeface.BOLD);
        prefHead.setPadding(dp(4), dp(16), 0, dp(6));
        settingsBody.addView(prefHead);

        LinearLayout prefCard = new LinearLayout(this);
        prefCard.setOrientation(LinearLayout.VERTICAL);
        prefCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));

        boolean keepBg = sp.getBoolean("keep_bg_active", false);
        prefCard.addView(makePrefRow(
            "Keep Active in Background",
            keepBg ? "Instant PC sends even when app is closed" : "Battery-saver • Receives queued files when opened",
            keepBg ? "ON" : "OFF",
            keepBg,
            v -> {
                boolean next = !sp.getBoolean("keep_bg_active", false);
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.setKeepBgActive(next);
                else {
                    sp.edit().putBoolean("keep_bg_active", next).apply();
                    DropLaneService.keepBgActive = next;
                }
                Toast.makeText(this, next ? "Background receive ON" : "Battery-saver mode ON", Toast.LENGTH_SHORT).show();
                renderSettingsTab();
            }
        ));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean camOn = DropLaneService.autoCameraSync;
        prefCard.addView(makePrefRow("Cam Sync", "Auto-send new camera photos to PC", camOn ? "ON" : "OFF", camOn, v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAutoCameraSync(!DropLaneService.autoCameraSync);
            renderSettingsTab();
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean autoU = DropLaneService.autoOpenLinks;
        prefCard.addView(makePrefRow("Auto-Open Links", "Open received links automatically", autoU ? "ON" : "OFF", autoU, v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAutoOpenLinks(!DropLaneService.autoOpenLinks);
            renderSettingsTab();
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean detectLinks = sp.getBoolean("detect_copied_links", true);
        prefCard.addView(makePrefRow(
            "Detect Copied Links",
            "Show quick Send to PC popup when you copy a URL (background on Android 9 / on open for Android 10+)",
            detectLinks ? "ON" : "OFF",
            detectLinks,
            v -> {
                boolean next = !sp.getBoolean("detect_copied_links", true);
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.setDetectCopiedLinks(next);
                else {
                    sp.edit().putBoolean("detect_copied_links", next).apply();
                    DropLaneService.detectCopiedLinks = next;
                }
                renderSettingsTab();
            }
        ));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean mirrorOn = DropLaneNotifService.isEnabled(this);
        prefCard.addView(makePrefRow("Message Mirror", "Show SMS & app alerts on PC", mirrorOn ? "ON" : "Setup", mirrorOn, v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                Toast.makeText(this, "Enable DropLane Message Mirror", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) {}
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean smsOk = checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED;
        prefCard.addView(makePrefRow("Sync All SMS", smsOk ? "Send phone SMS inbox to PC reader" : "Grant SMS access to read messages on PC", smsOk ? "Sync" : "Allow", smsOk, v -> {
            if (!smsOk) {
                requestPermissions(new String[]{Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS}, REQ_PERM);
                return;
            }
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) {
                new Thread(s::syncAllSmsMessages).start();
                Toast.makeText(this, "Syncing all SMS to PC...", Toast.LENGTH_SHORT).show();
            }
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean bgUnrestricted = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                bgUnrestricted = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception ignored) {}
        }
        final boolean isUnres = bgUnrestricted;
        prefCard.addView(makePrefRow("Background Receive", isUnres ? "Always ready even when app is closed" : "Allow unrestricted battery to receive with app closed", isUnres ? "ON" : "Allow", isUnres, v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    Intent bi = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
                    startActivity(bi);
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) {}
                }
            } else {
                Toast.makeText(this, "Background sync is already enabled", Toast.LENGTH_SHORT).show();
            }
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        String testSub = (DropLaneService.lastError != null && !DropLaneService.lastError.isEmpty())
            ? ("Last error: " + DropLaneService.lastError)
            : "Check PC reachability and latency";
        prefCard.addView(makePrefRow("Test Connection", testSub, "Test", false, v -> {
            Toast.makeText(this, "Testing connection...", Toast.LENGTH_SHORT).show();
            final String url = sp.getString("pc_url", DropLaneService.pcUrl);
            final String did = sp.getString("device_id", DropLaneService.deviceId);
            final String tok = sp.getString("auth_token", DropLaneService.authToken);
            new Thread(() -> {
                final String result = DropLaneService.testConnection(MainActivity.this, url, did, tok);
                runOnUiThread(() -> {
                    Toast.makeText(MainActivity.this, result, Toast.LENGTH_LONG).show();
                    if ("settings".equals(activeTab)) renderSettingsTab();
                });
            }).start();
        }));
        settingsBody.addView(prefCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3. Category Save Locations Card
        TextView saveLocHead = new TextView(this);
        saveLocHead.setText("SAVE LOCATIONS");
        saveLocHead.setTextColor(COL_MUTED);
        saveLocHead.setTextSize(11);
        saveLocHead.setTypeface(null, Typeface.BOLD);
        saveLocHead.setPadding(dp(4), dp(16), 0, dp(6));
        settingsBody.addView(saveLocHead);

        LinearLayout saveLocCard = new LinearLayout(this);
        saveLocCard.setOrientation(LinearLayout.VERTICAL);
        saveLocCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));
        String[][] saveCats = {
            {"videos", "Videos", "Includes .srt & .vtt subtitles"},
            {"images", "Images", "Photos & graphics"},
            {"documents", "Documents", "PDF, Office, TXT & more"},
            {"audio", "Audio", "Music & recordings"}
        };
        for (int ci = 0; ci < saveCats.length; ci++) {
            final int catIdx = ci;
            final String catKey = saveCats[ci][0];
            final String catLabel = saveCats[ci][1];
            final String catHint = saveCats[ci][2];
            String savedPath = sp.getString("save_dir_" + catKey, "");
            boolean isCustom = savedPath != null && !savedPath.trim().isEmpty();
            String dispPath = isCustom ? savedPath.trim().replace(Environment.getExternalStorageDirectory().getAbsolutePath(), "Internal Storage") : "Default (DropLane)";

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(10), dp(12), dp(10));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView tvTitle = new TextView(this);
            tvTitle.setText(catLabel);
            tvTitle.setTextColor(COL_TEXT);
            tvTitle.setTextSize(13.5f);
            tvTitle.setTypeface(null, Typeface.BOLD);
            col.addView(tvTitle);

            TextView tvSub = new TextView(this);
            tvSub.setText(catHint + " • " + dispPath);
            tvSub.setTextColor(COL_MUTED);
            tvSub.setTextSize(11);
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            col.addView(tvSub);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView defBtn = new TextView(this);
            defBtn.setText("Default");
            defBtn.setTextSize(11);
            defBtn.setTypeface(null, Typeface.BOLD);
            defBtn.setTextColor(!isCustom ? COL_ACCENT : COL_MUTED);
            defBtn.setBackground(roundRect(!isCustom ? COL_ACCENT_SOFT : COL_BG, !isCustom ? 0 : COL_BORDER, 10));
            defBtn.setPadding(dp(9), dp(5), dp(9), dp(5));
            defBtn.setOnClickListener(v -> {
                sp.edit().putString("save_dir_" + catKey, "").apply();
                renderSettingsTab();
            });
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dLp.leftMargin = dp(6);
            dLp.rightMargin = dp(5);
            row.addView(defBtn, dLp);

            TextView pickBtn = new TextView(this);
            pickBtn.setText("Choose");
            pickBtn.setTextSize(11);
            pickBtn.setTypeface(null, Typeface.BOLD);
            pickBtn.setTextColor(isCustom ? Color.WHITE : COL_ACCENT);
            pickBtn.setBackground(roundRect(isCustom ? COL_ACCENT : COL_ACCENT_SOFT, 0, 10));
            pickBtn.setPadding(dp(9), dp(5), dp(9), dp(5));
            pickBtn.setOnClickListener(v -> {
                try {
                    Intent pi = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    pi.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(pi, REQ_SAVE_DIR_BASE + catIdx);
                } catch (Exception e) {
                    Toast.makeText(this, "Folder picker unavailable", Toast.LENGTH_SHORT).show();
                }
            });
            row.addView(pickBtn);

            saveLocCard.addView(row);
            if (ci < saveCats.length - 1) {
                saveLocCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
        }
        settingsBody.addView(saveLocCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void renderChatFilterBars() {
        chatFilterBar.removeAllViews();
        String[][] types = {{"all","All"},{"text","Text"},{"link","Link"},{"image","Image"},{"video","Video"},{"file","File"}};
        for (String[] t : types) {
            boolean act = t[0].equals(chatTypeFilter);
            TextView b = new TextView(this);
            b.setText(t[1]);
            b.setTextSize(11.5f);
            b.setTypeface(null, Typeface.BOLD);
            b.setTextColor(act ? Color.WHITE : COL_MUTED);
            b.setBackground(roundRect(act ? COL_ACCENT : COL_BG, act ? 0 : COL_BORDER, 14));
            b.setPadding(dp(9), dp(4), dp(9), dp(4));
            b.setOnClickListener(v -> { chatTypeFilter = t[0]; renderChatTab(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(5);
            chatFilterBar.addView(b, lp);
        }
        chatLinkBar.removeAllViews();
        if ("link".equals(chatTypeFilter)) {
            chatLinkBar.setVisibility(View.VISIBLE);
            String[][] plats = {{"all","All"},{"facebook","Facebook"},{"youtube","YouTube"},{"instagram","Instagram"},{"other","Other"}};
            for (String[] p : plats) {
                boolean act = p[0].equals(chatLinkFilter);
                TextView b = new TextView(this);
                b.setText(p[1]);
                b.setTextSize(11);
                b.setTypeface(null, Typeface.BOLD);
                b.setTextColor(act ? Color.WHITE : COL_MUTED);
                b.setBackground(roundRect(act ? COL_ACCENT : COL_CARD, act ? 0 : COL_BORDER, 12));
                b.setPadding(dp(8), dp(3), dp(8), dp(3));
                b.setOnClickListener(v -> { chatLinkFilter = p[0]; renderChatTab(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = dp(5);
                chatLinkBar.addView(b, lp);
            }
        } else {
            chatLinkBar.setVisibility(View.GONE);
        }
    }

    private static String classifyChatCategory(DropLaneService.ChatEntry c) {
        if ("image".equals(c.kind) || "video".equals(c.kind) || "audio".equals(c.kind) || "file".equals(c.kind)) return c.kind;
        if (c.text != null && (c.text.contains("http://") || c.text.contains("https://"))) return "link";
        return "text";
    }

    private static String classifyLinkPlatform(String txt) {
        String low = txt == null ? "" : txt.toLowerCase();
        if (low.contains("facebook.com") || low.contains("fb.watch") || low.contains("fb.com")) return "facebook";
        if (low.contains("youtube.com") || low.contains("youtu.be")) return "youtube";
        if (low.contains("instagram.com") || low.contains("instagr.am")) return "instagram";
        return "other";
    }

    private void renderChatTab() {
        renderChatFilterBars();
        chatFeed.removeAllViews();
        chatPinnedBar.removeAllViews();
        List<DropLaneService.ChatEntry> list;
        synchronized (DropLaneService.chatList) { list = new ArrayList<>(DropLaneService.chatList); }

        boolean hasPin = false;
        for (int idx = list.size() - 1; idx >= 0; idx--) {
            DropLaneService.ChatEntry c = list.get(idx);
            if (c.pinned) {
                hasPin = true;
                TextView p = new TextView(this);
                p.setText("📌 " + c.text);
                p.setTextSize(12);
                p.setTextColor(COL_ACCENT);
                p.setSingleLine(true);
                p.setEllipsize(TextUtils.TruncateAt.END);
                p.setPadding(dp(8), dp(3), dp(8), dp(3));
                p.setBackground(roundRect(COL_CARD, COL_BORDER, 12));
                p.setOnClickListener(v -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("DropLane", c.text));
                    Toast.makeText(this, "Copied pinned item", Toast.LENGTH_SHORT).show();
                });
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                pLp.rightMargin = dp(6);
                chatPinnedBar.addView(p, pLp);
            }
        }
        chatPinnedBar.setVisibility(hasPin ? View.VISIBLE : View.GONE);

        List<DropLaneService.ChatEntry> filtered = new ArrayList<>();
        for (int idx = list.size() - 1; idx >= 0; idx--) {
            DropLaneService.ChatEntry c = list.get(idx);
            if (!chatQuery.isEmpty() && (c.text == null || !c.text.toLowerCase().contains(chatQuery))) continue;
            if (!"all".equals(chatTypeFilter)) {
                if (!chatTypeFilter.equals(classifyChatCategory(c))) continue;
                if ("link".equals(chatTypeFilter) && !"all".equals(chatLinkFilter)) {
                    if (!chatLinkFilter.equals(classifyLinkPlatform(c.text))) continue;
                }
            }
            filtered.add(c);
        }

        if (filtered.isEmpty()) {
            TextView emp = new TextView(this);
            emp.setText(chatQuery.isEmpty() ? "No messages yet" : "No matching messages");
            emp.setTextColor(COL_MUTED);
            emp.setGravity(Gravity.CENTER);
            emp.setPadding(0, dp(40), 0, 0);
            chatFeed.addView(emp);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("h:mm a", Locale.getDefault());
        for (DropLaneService.ChatEntry c : filtered) {
            boolean isMe = "mobile".equals(c.senderType);
            boolean isUnread = !isMe && c.ts > DropLaneService.lastSeenChatTs;

            LinearLayout msg = new LinearLayout(this);
            msg.setOrientation(LinearLayout.VERTICAL);
            msg.setGravity(isMe ? Gravity.END : Gravity.START);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mLp.bottomMargin = dp(8);

            if (!isMe) {
                TextView snd = new TextView(this);
                snd.setText(isUnread ? (c.senderName + " • NEW") : c.senderName);
                snd.setTextSize(11);
                snd.setTextColor(isUnread ? COL_ACCENT : COL_MUTED);
                if (isUnread) snd.setTypeface(null, Typeface.BOLD);
                msg.addView(snd);
            }

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView moreBtn = new TextView(this);
            moreBtn.setText("⋮");
            moreBtn.setTextColor(COL_MUTED);
            moreBtn.setTextSize(18);
            moreBtn.setTypeface(null, Typeface.BOLD);
            moreBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            moreBtn.setOnClickListener(v -> showChatItemMenu(c));

            View bblView;
            boolean hasMediaUrl = !TextUtils.isEmpty(c.mediaUrl);
            if ("image".equals(c.kind) && hasMediaUrl) {
                LinearLayout imgWrap = new LinearLayout(this);
                imgWrap.setOrientation(LinearLayout.VERTICAL);
                int strokeCol = isUnread ? COL_ACCENT : (isMe ? 0 : COL_BORDER);
                imgWrap.setBackground(roundRect(isMe ? COL_ACCENT : COL_CARD, strokeCol, 14));
                imgWrap.setPadding(dp(6), dp(6), dp(6), dp(6));

                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackgroundColor(COL_BG);
                LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(200), dp(155));
                imgWrap.addView(iv, ivLp);
                loadChatThumbAsync(c.mediaUrl, iv);

                TextView cap = new TextView(this);
                cap.setText(TextUtils.isEmpty(c.mediaName) ? "Photo" : c.mediaName);
                cap.setTextSize(11);
                cap.setMaxWidth(dp(200));
                cap.setSingleLine(true);
                cap.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                cap.setTextColor(isMe ? Color.WHITE : COL_MUTED);
                cap.setPadding(dp(4), dp(4), dp(4), dp(2));
                imgWrap.addView(cap);

                imgWrap.setOnClickListener(v -> openChatMediaExternal(c.mediaUrl));
                imgWrap.setOnLongClickListener(v -> { showChatItemMenu(c); return true; });
                bblView = imgWrap;
            } else if (hasMediaUrl && ("audio".equals(c.kind) || "video".equals(c.kind) || "file".equals(c.kind))) {
                LinearLayout fWrap = new LinearLayout(this);
                fWrap.setOrientation(LinearLayout.VERTICAL);
                int strokeCol = isUnread ? COL_ACCENT : (isMe ? 0 : COL_BORDER);
                fWrap.setBackground(roundRect(isMe ? COL_ACCENT : COL_CARD, strokeCol, 16));
                fWrap.setPadding(dp(12), dp(10), dp(12), dp(10));

                TextView bbl = new TextView(this);
                String prefix = "audio".equals(c.kind) ? "🎤 " : ("video".equals(c.kind) ? "▶ " : "📎 ");
                bbl.setText(prefix + c.mediaName);
                bbl.setTextSize(14);
                bbl.setTypeface(null, Typeface.BOLD);
                bbl.setTextColor(isMe ? Color.WHITE : COL_TEXT);
                bbl.setMaxWidth(dp(230));
                fWrap.addView(bbl);

                TextView tapHint = new TextView(this);
                tapHint.setText("Tap to open");
                tapHint.setTextSize(11);
                tapHint.setTextColor(isMe ? Color.parseColor("#E0F2FE") : COL_MUTED);
                tapHint.setPadding(0, dp(2), 0, 0);
                fWrap.addView(tapHint);

                fWrap.setOnClickListener(v -> openChatMediaExternal(c.mediaUrl));
                fWrap.setOnLongClickListener(v -> { showChatItemMenu(c); return true; });
                bblView = fWrap;
            } else {
                TextView bbl = new TextView(this);
                bbl.setAutoLinkMask(Linkify.WEB_URLS);
                bbl.setLinksClickable(true);
                bbl.setText(c.text);
                bbl.setTextSize(14);
                bbl.setTextColor(isMe ? Color.WHITE : COL_TEXT);
                int strokeCol = isUnread ? COL_ACCENT : (isMe ? 0 : COL_BORDER);
                bbl.setBackground(roundRect(isMe ? COL_ACCENT : COL_CARD, strokeCol, 16));
                bbl.setPadding(dp(12), dp(8), dp(12), dp(8));
                bbl.setMaxWidth(dp(250));
                bbl.setLinkTextColor(isMe ? Color.WHITE : COL_ACCENT);
                bbl.setTextIsSelectable(true);
                bbl.setHighlightColor(isMe ? Color.parseColor("#66FFFFFF") : COL_ACCENT_SOFT);
                bblView = bbl;
            }

            if (isMe) { row.addView(moreBtn); row.addView(bblView); }
            else { row.addView(bblView); row.addView(moreBtn); }
            msg.addView(row);

            if (c.pinned) {
                TextView pTag = new TextView(this);
                pTag.setText("📌 Pinned");
                pTag.setTextSize(10);
                pTag.setTextColor(COL_ACCENT);
                msg.addView(pTag);
            }

            if (c.ts > 0) {
                TextView tm = new TextView(this);
                tm.setText(fmt.format(new Date(c.ts)));
                tm.setTextSize(10);
                tm.setTextColor(COL_MUTED);
                msg.addView(tm);
            }
            chatFeed.addView(msg, mLp);
        }
    }

    private void showChatItemMenu(final DropLaneService.ChatEntry c) {
        if (c == null) return;
        boolean hasMedia = !TextUtils.isEmpty(c.mediaUrl);
        List<String> opts = new ArrayList<>();
        opts.add(c.pinned ? "Unpin" : "Pin");
        opts.add("Copy");
        if (hasMedia) {
            opts.add("Open");
            opts.add("Save to phone");
        }
        opts.add("Remove");
        String[] arr = opts.toArray(new String[0]);
        new AlertDialog.Builder(this)
            .setItems(arr, (d, idx) -> {
                String choice = arr[idx];
                DropLaneService s = DropLaneService.getInstance();
                if ("Pin".equals(choice) || "Unpin".equals(choice)) {
                    if (s != null) s.togglePinChat(c.id);
                } else if ("Copy".equals(choice)) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    String val = hasMedia && TextUtils.isEmpty(c.text) ? c.mediaName : c.text;
                    cm.setPrimaryClip(ClipData.newPlainText("DropLane", val != null ? val : ""));
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                } else if ("Open".equals(choice)) {
                    openChatMediaExternal(c.mediaUrl);
                } else if ("Save to phone".equals(choice)) {
                    if (s != null) s.downloadChatMediaToPhone(c.mediaUrl, c.mediaName);
                } else if ("Remove".equals(choice)) {
                    if (s != null) s.deleteChatMessage(c.id);
                }
            })
            .show();
    }

    private View makeTransferRow(DropLaneService.TransferEntry e, boolean showOpen) {
        LinearLayout card = new LinearLayout(this);
        boolean isSelected = showOpen && e.localPath != null && recvSelectMode && recvSelectedPaths.contains(e.localPath);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(isSelected ? COL_ACCENT_SOFT : COL_CARD, isSelected ? COL_ACCENT : COL_BORDER, 14));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        if (showOpen && "done".equals(e.status) && e.localPath != null) {
            final String lpSel = e.localPath;
            card.setOnLongClickListener(v -> {
                recvSelectMode = true;
                recvSelectedPaths.add(lpSel);
                renderReceiveTab();
                return true;
            });
            card.setOnClickListener(v -> {
                if (recvSelectMode) {
                    if (recvSelectedPaths.contains(lpSel)) recvSelectedPaths.remove(lpSel);
                    else recvSelectedPaths.add(lpSel);
                    if (recvSelectedPaths.isEmpty()) recvSelectMode = false;
                    renderReceiveTab();
                }
            });
        }
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.bottomMargin = dp(8);
        card.setLayoutParams(cLp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(this);
        name.setText(e.name);
        name.setTextColor(COL_TEXT);
        name.setTextSize(13.5f);
        name.setTypeface(null, Typeface.BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView sz = new TextView(this);
        sz.setText(fmtBytes(e.size));
        sz.setTextColor(COL_MUTED);
        sz.setTextSize(12);
        top.addView(sz);
        card.addView(top);

        if ("active".equals(e.status)) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            int pct = e.size > 0 ? (int) Math.min(100, (e.loaded * 100L) / e.size) : 0;
            pb.setMax(100);
            pb.setProgress(pct);
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
            pLp.topMargin = dp(6);
            pLp.bottomMargin = dp(4);
            card.addView(pb, pLp);
        }

        LinearLayout bot = new LinearLayout(this);
        bot.setOrientation(LinearLayout.HORIZONTAL);
        bot.setGravity(Gravity.CENTER_VERTICAL);
        TextView st = new TextView(this);
        boolean isErr = "error".equals(e.status) || "blocked".equals(e.status);
        if ("done".equals(e.status)) st.setText("Done");
        else if ("skipped".equals(e.status)) st.setText("Skipped (already exists)");
        else if ("blocked".equals(e.status)) st.setText("Permission not granted");
        else if ("error".equals(e.status)) st.setText("Failed");
        else {
            int pct = e.size > 0 ? (int) Math.min(100, (e.loaded * 100L) / e.size) : 0;
            st.setText(pct + "% • " + fmtSpeed(e.speedBps));
        }
        st.setTextColor(isErr ? Color.parseColor("#DC2626") : COL_ACCENT);
        st.setTextSize(12);
        st.setTypeface(null, Typeface.BOLD);
        bot.addView(st, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (showOpen && "done".equals(e.status) && e.localPath != null) {
            final String lpStr = e.localPath;
            final String displayName = e.name;
            TextView of = new TextView(this);
            of.setText("Open Folder");
            of.setTextColor(COL_ACCENT);
            of.setTextSize(12.5f);
            of.setTypeface(null, Typeface.BOLD);
            of.setPadding(dp(6), dp(4), dp(8), dp(4));
            of.setOnClickListener(v -> openFolderContaining(lpStr.startsWith("content://") ? null : new File(lpStr)));
            bot.addView(of);

            TextView op = new TextView(this);
            op.setText("Open");
            op.setTextColor(COL_ACCENT);
            op.setTextSize(12.5f);
            op.setTypeface(null, Typeface.BOLD);
            op.setPadding(dp(4), dp(4), dp(2), dp(4));
            op.setOnClickListener(v -> {
                if (lpStr.startsWith("content://")) {
                    openContentUri(lpStr, displayName);
                } else {
                    openLocalFile(new File(lpStr));
                }
            });
            bot.addView(op);
        }
        card.addView(bot);
        return card;
    }

    private String resolveMimeType(Uri uri, String fileName) {
        String mime = null;
        if (uri != null && "content".equals(uri.getScheme())) {
            try {
                String t = getContentResolver().getType(uri);
                if (t != null && !t.isEmpty() && !"application/octet-stream".equalsIgnoreCase(t)) {
                    mime = t;
                }
            } catch (Exception ignored) {}
        }
        if (mime == null && fileName != null) {
            mime = DropLaneFileProvider.mimeForName(fileName);
        }
        if (mime == null && uri != null && uri.getLastPathSegment() != null) {
            mime = DropLaneFileProvider.mimeForName(uri.getLastPathSegment());
        }
        return (mime != null && !mime.isEmpty()) ? mime : "*/*";
    }

    private boolean checkCanInstallApk(String mime, String fileName) {
        boolean isApk = "application/vnd.android.package-archive".equalsIgnoreCase(mime)
            || (fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".apk"));
        if (isApk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "Allow 'Install unknown apps' for DropLane, then tap Open again", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                String msg = e.getMessage() != null && !e.getMessage().isEmpty() ? e.getMessage() : "Open Settings > Install unknown apps";
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
            return false;
        }
        return true;
    }

    private void openContentUri(String uriStr, String fileName) {
        Uri u = Uri.parse(uriStr);
        String mime = resolveMimeType(u, fileName);
        if (fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            mime = "application/vnd.android.package-archive";
        }
        if (!checkCanInstallApk(mime, fileName)) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(u, mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            i.setClipData(android.content.ClipData.newRawUri("file", u));
        } catch (Exception ignored) {}
        try {
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent chooser = new Intent(Intent.ACTION_VIEW);
                chooser.setDataAndType(u, "*/*");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(chooser, "Open with"));
            } catch (Exception e2) {
                String msg = e2.getMessage() != null && !e2.getMessage().isEmpty() ? e2.getMessage() : e.getMessage();
                Toast.makeText(this, (msg != null && !msg.isEmpty()) ? msg : ("No app found to open " + (fileName != null ? fileName : "file")), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void openFolderContaining(File f) {
        File dir = f != null ? f.getParentFile() : null;
        if (dir == null) dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
        showFolderDialog(dir, f != null ? f.getName() : null);
    }

    private File resolveExistingSavedFile(File f) {
        if (f != null && f.exists()) return f;
        if (f == null) return null;
        String nm = f.getName();
        File dlDef = new File(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane"), nm);
        if (dlDef.exists()) return dlDef;
        android.content.SharedPreferences sp = getSharedPreferences("droplane", MODE_PRIVATE);
        for (String cat : SAVE_CAT_KEYS) {
            String custom = sp.getString("save_dir_" + cat, "");
            if (custom != null && !custom.trim().isEmpty()) {
                File cand = new File(new File(custom.trim()), nm);
                if (cand.exists()) return cand;
            }
        }
        return f;
    }

    private void openFolder(File dir) {
        showFolderDialog(dir, null);
    }

    private String formatSimpleSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(java.util.Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(java.util.Locale.US, "%.1f MB", mb);
        return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0);
    }

    private void showFolderDialog(File dir, String highlightName) {
        if (dir == null) {
            dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
        }
        if (!dir.exists()) dir.mkdirs();
        final File targetDir = dir;

        String readablePath = targetDir.getAbsolutePath();
        try {
            String extPath = Environment.getExternalStorageDirectory().getAbsolutePath();
            if (readablePath.startsWith(extPath)) {
                readablePath = "Internal Storage" + readablePath.substring(extPath.length());
            }
        } catch (Exception ignored) {}

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView pathTv = new TextView(this);
        pathTv.setText(readablePath);
        pathTv.setTextColor(COL_MUTED);
        pathTv.setTextSize(11.5f);
        pathTv.setPadding(dp(4), 0, dp(4), dp(8));
        container.addView(pathTv);

        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        File[] raw = targetDir.listFiles();
        List<File> files = new ArrayList<>();
        if (raw != null) {
            for (File f : raw) {
                if (f != null && f.isFile()) files.add(f);
            }
        }
        java.util.Collections.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        final AlertDialog[] dlgRef = new AlertDialog[1];
        if (files.isEmpty()) {
            TextView emptyTv = new TextView(this);
            emptyTv.setText("No files in this folder yet.");
            emptyTv.setTextColor(COL_MUTED);
            emptyTv.setTextSize(13.5f);
            emptyTv.setPadding(dp(8), dp(18), dp(8), dp(18));
            emptyTv.setGravity(Gravity.CENTER);
            list.addView(emptyTv);
        } else {
            for (int idx = 0; idx < files.size(); idx++) {
                final File file = files.get(idx);
                boolean isMatch = highlightName != null && highlightName.equalsIgnoreCase(file.getName());
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(10), dp(10), dp(10));
                if (isMatch) {
                    row.setBackground(roundRect(COL_ACCENT_SOFT, 0, 10));
                }

                TextView nmTv = new TextView(this);
                nmTv.setText(file.getName());
                nmTv.setTextColor(COL_TEXT);
                nmTv.setTextSize(13.5f);
                nmTv.setSingleLine(true);
                nmTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                if (isMatch) nmTv.setTypeface(null, Typeface.BOLD);
                row.addView(nmTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView szTv = new TextView(this);
                szTv.setText(formatSimpleSize(file.length()));
                szTv.setTextColor(COL_MUTED);
                szTv.setTextSize(11.5f);
                LinearLayout.LayoutParams szLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                szLp.leftMargin = dp(10);
                row.addView(szTv, szLp);

                row.setOnClickListener(v -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    openLocalFile(file);
                });
                list.addView(row);
                if (idx < files.size() - 1) {
                    list.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                }
            }
        }
        sv.addView(list);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svLp.weight = 1f;
        container.addView(sv, svLp);

        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("Folder: " + targetDir.getName())
            .setView(container)
            .setPositiveButton("System Files", (d, w) -> openInSystemFilesApp(targetDir))
            .setNeutralButton("Copy Path", (d, w) -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DropLane Folder", targetDir.getAbsolutePath()));
                } catch (Exception ignored) {}
                Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Close", null)
            .create();
        dlgRef[0] = dlg;
        dlg.show();
    }

    private void openInSystemFilesApp(File dir) {
        try {
            Intent dl = new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS);
            if (dl.resolveActivity(getPackageManager()) != null) {
                startActivity(dl);
                return;
            }
        } catch (Exception ignored) {}
        String[] pkgs = {"com.huawei.hidisk", "com.google.android.documentsui", "com.android.documentsui"};
        for (String pkg : pkgs) {
            try {
                Intent li = getPackageManager().getLaunchIntentForPackage(pkg);
                if (li != null) {
                    startActivity(li);
                    return;
                }
            } catch (Exception ignored) {}
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DropLane Folder", dir.getAbsolutePath()));
        } catch (Exception ignored) {}
        Toast.makeText(this, dir.getAbsolutePath(), Toast.LENGTH_LONG).show();
    }

    private void openLocalFile(File input) {
        File f = resolveExistingSavedFile(input);
        if (f == null || !f.exists()) {
            String name = input != null ? input.getName() : "file";
            Toast.makeText(this, "File not found: " + name, Toast.LENGTH_LONG).show();
            return;
        }
        Uri u;
        try {
            u = DropLaneFileProvider.uriForFile(f);
        } catch (Exception e) {
            Toast.makeText(this, "Cannot access file: " + (e.getMessage() != null ? e.getMessage() : f.getName()), Toast.LENGTH_LONG).show();
            return;
        }
        String mime = resolveMimeType(u, f.getName());
        if (f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            mime = "application/vnd.android.package-archive";
        }
        if (!checkCanInstallApk(mime, f.getName())) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                i.setClipData(android.content.ClipData.newRawUri("file", u));
            } catch (Exception ignored) {}
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent chooser = new Intent(Intent.ACTION_VIEW);
                chooser.setDataAndType(u, "*/*");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(chooser, "Open with"));
            } catch (Exception e2) {
                String msg = e2.getMessage() != null && !e2.getMessage().isEmpty() ? e2.getMessage() : e.getMessage();
                Toast.makeText(this, (msg != null && !msg.isEmpty()) ? msg : ("No app can open " + f.getName()), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void openPicker(String mime, int code) {
        if (code == REQ_MEDIA) {
            // 1. Prefer native Android Photo Picker (Android 13+ or backported via Play Services)
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    Intent pp = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
                    int max = 50;
                    try { max = Math.min(100, android.provider.MediaStore.getPickImagesMaxLimit()); } catch (Exception ignored) {}
                    pp.putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, max);
                    pp.setType("*/*");
                    pp.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                    if (pp.resolveActivity(getPackageManager()) != null) {
                        startActivityForResult(pp, code);
                        return;
                    }
                } catch (Exception ignored) {}
            }
            // 2. Older Android / OEM devices (e.g. Huawei EMUI INE-LX2) where ACTION_PICK breaks multi-select:
            // use the built-in Gallery Multi-Select Picker querying MediaStore directly.
            boolean hasRead = Build.VERSION.SDK_INT >= 33
                ? checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                : checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            if (hasRead) {
                openInAppGalleryPicker();
            } else {
                Toast.makeText(this, "Allow storage permission for Gallery grid (opening System Picker)", Toast.LENGTH_SHORT).show();
                requestBasicPermissions();
                openSystemMultiMediaPicker();
            }
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, code != REQ_CHAT_FILE);
        if (mime.contains(" ")) {
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        } else {
            i.setType(mime);
        }
        startActivityForResult(i, code);
    }

    private void openSystemMultiMediaPicker() {
        try {
            Intent gc = new Intent(Intent.ACTION_GET_CONTENT);
            gc.addCategory(Intent.CATEGORY_OPENABLE);
            gc.setType("*/*");
            gc.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
            gc.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(gc, "Select photos & videos"), REQ_MEDIA);
        } catch (Exception e) {
            Intent od = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            od.addCategory(Intent.CATEGORY_OPENABLE);
            od.setType("*/*");
            od.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
            od.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(od, REQ_MEDIA);
        }
    }

    private static class GalleryItem {
        long id;
        Uri uri;
        String name;
        boolean isVideo;
        long dateSec;
    }

    private void openInAppGalleryPicker() {
        final android.app.Dialog dlg = new android.app.Dialog(this, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COL_BG);

        // Header
        final LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(COL_CARD);
        header.setPadding(dp(12), dp(10), dp(10), dp(10));

        final LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        final TextView titleTv = new TextView(this);
        titleTv.setText("Select Media");
        titleTv.setTextColor(COL_TEXT);
        titleTv.setTextSize(17);
        titleTv.setTypeface(null, Typeface.BOLD);
        final TextView countTv = new TextView(this);
        countTv.setText("Tap or long-press items • 0 selected");
        countTv.setTextColor(COL_MUTED);
        countTv.setTextSize(12);
        titleCol.addView(titleTv);
        titleCol.addView(countTv);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView sysBtn = new TextView(this);
        sysBtn.setText("System Picker");
        sysBtn.setTextColor(COL_ACCENT);
        sysBtn.setTextSize(12);
        sysBtn.setTypeface(null, Typeface.BOLD);
        sysBtn.setBackground(roundRect(COL_ACCENT_SOFT, COL_ACCENT, 10));
        sysBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        sysBtn.setOnClickListener(v -> {
            dlg.dismiss();
            openSystemMultiMediaPicker();
        });
        header.addView(sysBtn);

        final TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(COL_TEXT);
        closeBtn.setTextSize(18);
        closeBtn.setPadding(dp(12), dp(4), dp(6), dp(4));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        header.addView(closeBtn);
        root.addView(header);
        root.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // Filter bar: All | Photos | Videos
        final LinearLayout filterBar = new LinearLayout(this);
        filterBar.setOrientation(LinearLayout.HORIZONTAL);
        filterBar.setBackgroundColor(COL_CARD);
        filterBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        final String[] filterMode = {"all"};
        final List<GalleryItem> allItems = new ArrayList<>();
        final List<GalleryItem> shownItems = new ArrayList<>();
        final java.util.LinkedHashMap<Uri, GalleryItem> selected = new java.util.LinkedHashMap<>();
        final LruCache<String, Bitmap> thumbCache = new LruCache<String, Bitmap>(4 * 1024 * 1024) {
            @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
        };

        final TextView chipAll = new TextView(this);
        final TextView chipPhotos = new TextView(this);
        final TextView chipVideos = new TextView(this);
        final TextView sendBtn = new TextView(this);
        final TextView selAllBtn = new TextView(this);
        final TextView loadingTv = new TextView(this);

        final Runnable updateBar = () -> {
            int n = selected.size();
            countTv.setText(n == 0 ? "Tap or long-press items • 0 selected" : n + " selected");
            sendBtn.setText(n > 0 ? "Send Selected (" + n + ")" : "Send Selected");
            sendBtn.setAlpha(n > 0 ? 1f : 0.45f);
            sendBtn.setEnabled(n > 0);
            boolean allShownSel = !shownItems.isEmpty();
            for (GalleryItem gi : shownItems) {
                if (!selected.containsKey(gi.uri)) { allShownSel = false; break; }
            }
            selAllBtn.setText(allShownSel ? "Clear" : "Select All");
            for (TextView[] pair : new TextView[][]{{chipAll}, {chipPhotos}, {chipVideos}}) {
                TextView c = pair[0];
                String tag = (String) c.getTag();
                boolean act = filterMode[0].equals(tag);
                c.setBackground(roundRect(act ? COL_ACCENT : COL_ACCENT_SOFT, act ? 0 : COL_BORDER, 14));
                c.setTextColor(act ? Color.WHITE : COL_TEXT);
            }
        };

        for (Object[] def : new Object[][]{{chipAll, "All", "all"}, {chipPhotos, "Photos", "photo"}, {chipVideos, "Videos", "video"}}) {
            TextView c = (TextView) def[0];
            c.setText((String) def[1]);
            c.setTag(def[2]);
            c.setTextSize(12.5f);
            c.setTypeface(null, Typeface.BOLD);
            c.setPadding(dp(12), dp(6), dp(12), dp(6));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(8);
            filterBar.addView(c, clp);
        }
        root.addView(filterBar);

        loadingTv.setText("Loading gallery...");
        loadingTv.setTextColor(COL_MUTED);
        loadingTv.setTextSize(13.5f);
        loadingTv.setGravity(Gravity.CENTER);
        loadingTv.setPadding(dp(16), dp(36), dp(16), dp(16));
        root.addView(loadingTv);

        final android.widget.GridView grid = new android.widget.GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(3));
        grid.setVerticalSpacing(dp(3));
        grid.setPadding(dp(3), dp(3), dp(3), dp(3));
        grid.setClipToPadding(false);
        grid.setStretchMode(android.widget.GridView.STRETCH_COLUMN_WIDTH);
        final int cellPx = Math.max(dp(96), (getResources().getDisplayMetrics().widthPixels - dp(12)) / 3);

        final android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return shownItems.size(); }
            @Override public Object getItem(int pos) { return shownItems.get(pos); }
            @Override public long getItemId(int pos) { return shownItems.get(pos).id; }

            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                final GalleryItem it = shownItems.get(pos);
                FrameLayout cell;
                ImageView iv;
                TextView badge;
                View border;
                if (convertView instanceof FrameLayout && convertView.getTag() instanceof View[]) {
                    cell = (FrameLayout) convertView;
                    View[] refs = (View[]) cell.getTag();
                    iv = (ImageView) refs[0];
                    badge = (TextView) refs[1];
                    border = refs[2];
                } else {
                    cell = new FrameLayout(MainActivity.this);
                    cell.setLayoutParams(new android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellPx));
                    cell.setBackgroundColor(Color.parseColor("#E2E8F0"));
                    iv = new ImageView(MainActivity.this);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    cell.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                    border = new View(MainActivity.this);
                    cell.addView(border, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                    TextView vidTag = new TextView(MainActivity.this);
                    vidTag.setText("▶ VIDEO");
                    vidTag.setTextColor(Color.WHITE);
                    vidTag.setTextSize(9.5f);
                    vidTag.setTypeface(null, Typeface.BOLD);
                    vidTag.setBackground(roundRect(Color.argb(170, 0, 0, 0), 0, 6));
                    vidTag.setPadding(dp(5), dp(2), dp(5), dp(2));
                    FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
                    vlp.setMargins(dp(4), 0, 0, dp(4));
                    cell.addView(vidTag, vlp);

                    badge = new TextView(MainActivity.this);
                    badge.setGravity(Gravity.CENTER);
                    badge.setTextSize(12);
                    badge.setTypeface(null, Typeface.BOLD);
                    FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.END);
                    blp.setMargins(0, dp(5), dp(5), 0);
                    cell.addView(badge, blp);

                    cell.setTag(new View[]{iv, badge, border, vidTag});
                }
                View[] refs = (View[]) cell.getTag();
                TextView vidTag = (TextView) refs[3];
                vidTag.setVisibility(it.isVideo ? View.VISIBLE : View.GONE);

                boolean isSel = selected.containsKey(it.uri);
                GradientDrawable bd = new GradientDrawable();
                bd.setColor(isSel ? Color.argb(48, 0, 148, 198) : Color.TRANSPARENT);
                if (isSel) bd.setStroke(dp(3), COL_ACCENT);
                border.setBackground(bd);

                badge.setText(isSel ? "✓" : "");
                badge.setTextColor(Color.WHITE);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(isSel ? COL_ACCENT : Color.argb(95, 0, 0, 0));
                bg.setStroke(dp(2), Color.WHITE);
                badge.setBackground(bg);

                final String cacheKey = (it.isVideo ? "v_" : "i_") + it.id;
                iv.setTag(cacheKey);
                Bitmap cached = thumbCache.get(cacheKey);
                if (cached != null && !cached.isRecycled()) {
                    iv.setImageBitmap(cached);
                } else {
                    iv.setImageDrawable(null);
                    imgPool.execute(() -> {
                        Bitmap bmp = loadGalleryThumb(it);
                        if (bmp != null) {
                            thumbCache.put(cacheKey, bmp);
                            runOnUiThread(() -> {
                                if (cacheKey.equals(iv.getTag())) iv.setImageBitmap(bmp);
                            });
                        }
                    });
                }
                return cell;
            }
        };
        grid.setAdapter(adapter);

        final Runnable applyFilter = () -> {
            shownItems.clear();
            for (GalleryItem gi : allItems) {
                if ("photo".equals(filterMode[0]) && gi.isVideo) continue;
                if ("video".equals(filterMode[0]) && !gi.isVideo) continue;
                shownItems.add(gi);
            }
            loadingTv.setVisibility(shownItems.isEmpty() ? View.VISIBLE : View.GONE);
            if (shownItems.isEmpty() && !allItems.isEmpty()) {
                loadingTv.setText("No matching items");
            }
            adapter.notifyDataSetChanged();
            updateBar.run();
        };

        View.OnClickListener filterClick = v -> {
            filterMode[0] = (String) v.getTag();
            applyFilter.run();
        };
        chipAll.setOnClickListener(filterClick);
        chipPhotos.setOnClickListener(filterClick);
        chipVideos.setOnClickListener(filterClick);

        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shownItems.size()) return;
            GalleryItem it = shownItems.get(position);
            if (selected.containsKey(it.uri)) selected.remove(it.uri);
            else selected.put(it.uri, it);
            adapter.notifyDataSetChanged();
            updateBar.run();
        });
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shownItems.size()) return false;
            GalleryItem it = shownItems.get(position);
            if (!selected.containsKey(it.uri)) selected.put(it.uri, it);
            adapter.notifyDataSetChanged();
            updateBar.run();
            return true;
        });

        root.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // Bottom bar
        final LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setBackgroundColor(COL_CARD);
        bottom.setPadding(dp(12), dp(10), dp(12), dp(12));

        selAllBtn.setText("Select All");
        selAllBtn.setTextColor(COL_ACCENT);
        selAllBtn.setTextSize(13.5f);
        selAllBtn.setTypeface(null, Typeface.BOLD);
        selAllBtn.setPadding(dp(10), dp(8), dp(14), dp(8));
        selAllBtn.setOnClickListener(v -> {
            boolean allShownSel = !shownItems.isEmpty();
            for (GalleryItem gi : shownItems) {
                if (!selected.containsKey(gi.uri)) { allShownSel = false; break; }
            }
            if (allShownSel) {
                for (GalleryItem gi : shownItems) selected.remove(gi.uri);
            } else {
                for (GalleryItem gi : shownItems) selected.put(gi.uri, gi);
            }
            adapter.notifyDataSetChanged();
            updateBar.run();
        });
        bottom.addView(selAllBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBtn.setText("Send Selected");
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTextSize(14);
        sendBtn.setTypeface(null, Typeface.BOLD);
        sendBtn.setBackground(roundRect(COL_ACCENT, 0, 12));
        sendBtn.setPadding(dp(18), dp(10), dp(18), dp(10));
        sendBtn.setOnClickListener(v -> {
            if (selected.isEmpty()) return;
            List<Uri> uris = new ArrayList<>(selected.keySet());
            dlg.dismiss();
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) {
                s.enqueueUris(uris);
                Toast.makeText(this, "Queued " + uris.size() + " media item(s) to send", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Service not ready — please try again", Toast.LENGTH_SHORT).show();
            }
        });
        bottom.addView(sendBtn);
        root.addView(bottom);

        updateBar.run();
        dlg.setContentView(root);
        dlg.show();

        // Load recent images & videos off the UI thread
        imgPool.execute(() -> {
            List<GalleryItem> loaded = queryDeviceMedia(300);
            runOnUiThread(() -> {
                allItems.clear();
                allItems.addAll(loaded);
                if (allItems.isEmpty()) {
                    loadingTv.setText("No photos or videos found. Tap System Picker.");
                    loadingTv.setVisibility(View.VISIBLE);
                } else {
                    applyFilter.run();
                }
            });
        });
    }

    private List<GalleryItem> queryDeviceMedia(int maxTotal) {
        List<GalleryItem> list = new ArrayList<>();
        String[] proj = new String[]{
            android.provider.MediaStore.MediaColumns._ID,
            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED
        };
        try (android.database.Cursor c = getContentResolver().query(
            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            proj, null, null,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
        )) {
            int n = 0;
            while (c != null && c.moveToNext() && n < maxTotal) {
                GalleryItem gi = new GalleryItem();
                gi.id = c.getLong(0);
                gi.name = c.getString(1);
                gi.dateSec = c.getLong(2);
                gi.isVideo = false;
                gi.uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, gi.id);
                list.add(gi);
                n++;
            }
        } catch (Exception ignored) {}
        try (android.database.Cursor c = getContentResolver().query(
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            proj, null, null,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
        )) {
            int n = 0;
            while (c != null && c.moveToNext() && n < maxTotal) {
                GalleryItem gi = new GalleryItem();
                gi.id = c.getLong(0);
                gi.name = c.getString(1);
                gi.dateSec = c.getLong(2);
                gi.isVideo = true;
                gi.uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, gi.id);
                list.add(gi);
                n++;
            }
        } catch (Exception ignored) {}
        java.util.Collections.sort(list, (a, b) -> Long.compare(b.dateSec, a.dateSec));
        if (list.size() > maxTotal) return new ArrayList<>(list.subList(0, maxTotal));
        return list;
    }

    @SuppressWarnings("deprecation")
    private Bitmap loadGalleryThumb(GalleryItem it) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                return getContentResolver().loadThumbnail(it.uri, new android.util.Size(256, 256), null);
            }
            if (it.isVideo) {
                return android.provider.MediaStore.Video.Thumbnails.getThumbnail(
                    getContentResolver(), it.id, android.provider.MediaStore.Video.Thumbnails.MINI_KIND, null
                );
            }
            return android.provider.MediaStore.Images.Thumbnails.getThumbnail(
                getContentResolver(), it.id, android.provider.MediaStore.Images.Thumbnails.MINI_KIND, null
            );
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req >= REQ_SAVE_DIR_BASE && req < REQ_SAVE_DIR_BASE + SAVE_CAT_KEYS.length) {
            Uri treeUri = data.getData();
            if (treeUri != null) {
                String resolved = resolveTreeUriPath(treeUri);
                if (resolved != null && !resolved.isEmpty()) {
                    String catKey = SAVE_CAT_KEYS[req - REQ_SAVE_DIR_BASE];
                    getSharedPreferences("droplane", MODE_PRIVATE).edit()
                        .putString("save_dir_" + catKey, resolved)
                        .apply();
                    Toast.makeText(this, "Saved folder updated", Toast.LENGTH_SHORT).show();
                    if ("settings".equals(activeTab)) renderSettingsTab();
                    else renderReceiveTab();
                } else {
                    Toast.makeText(this, "Select a folder on Internal Storage", Toast.LENGTH_SHORT).show();
                }
            }
            return;
        }
        if (req == REQ_CHAT_FILE) {
            Uri u = data.getData();
            DropLaneService s = DropLaneService.getInstance();
            if (u != null && s != null) s.sendChatFileUri(u);
            return;
        }
        List<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.enqueueUris(uris);
        }
    }

    private void openChatMediaExternal(String relUrl) {
        try {
            String full = DropLaneService.pcUrl + relUrl;
            if (!TextUtils.isEmpty(DropLaneService.authToken)) {
                full += (full.contains("?") ? "&" : "?") + "token=" + Uri.encode(DropLaneService.authToken);
            }
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(full)));
        } catch (Exception ignored) {}
    }

    private void loadChatThumbAsync(String mediaUrl, ImageView iv) {
        Bitmap cached = chatThumbCache.get(mediaUrl);
        if (cached != null && !cached.isRecycled()) {
            iv.setImageBitmap(cached);
            return;
        }
        iv.setTag(mediaUrl);
        imgPool.execute(() -> {
            try {
                String full = DropLaneService.pcUrl + mediaUrl;
                HttpURLConnection c = (HttpURLConnection) new URL(full).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(8000);
                if (!TextUtils.isEmpty(DropLaneService.authToken)) {
                    c.setRequestProperty("x-droplane-token", DropLaneService.authToken);
                }
                if (c.getResponseCode() != 200) return;
                byte[] raw;
                try (InputStream is = c.getInputStream(); java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    int total = 0;
                    while ((n = is.read(buf)) > 0) {
                        total += n;
                        if (total > 20 * 1024 * 1024) return;
                        bos.write(buf, 0, n);
                    }
                    raw = bos.toByteArray();
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
                int sample = 1;
                while (opts.outWidth / sample > 480 || opts.outHeight / sample > 480) sample *= 2;
                BitmapFactory.Options dec = new BitmapFactory.Options();
                dec.inSampleSize = sample;
                Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, dec);
                if (bmp != null) {
                    chatThumbCache.put(mediaUrl, bmp);
                    runOnUiThread(() -> {
                        if (mediaUrl.equals(iv.getTag())) iv.setImageBitmap(bmp);
                    });
                }
            } catch (Exception ignored) {}
        });
    }

    private String resolveTreeUriPath(Uri treeUri) {
        try {
            String docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && docId.startsWith("primary:")) {
                String rel = docId.substring("primary:".length());
                File base = Environment.getExternalStorageDirectory();
                return rel.isEmpty() ? base.getAbsolutePath() : new File(base, rel).getAbsolutePath();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void showRoundedConfirmDialog(String titleText, String msgText, Runnable onConfirm) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundRect(COL_CARD, COL_BORDER, 18));
        box.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(COL_TEXT);
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(8);
        box.addView(title, tLp);

        TextView msg = new TextView(this);
        msg.setText(msgText);
        msg.setTextColor(COL_MUTED);
        msg.setTextSize(14);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mLp.bottomMargin = dp(16);
        box.addView(msg, mLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(COL_MUTED);
        cancelBtn.setTextSize(13.5f);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setBackground(roundRect(COL_BG, COL_BORDER, 12));
        cancelBtn.setPadding(dp(16), dp(9), dp(16), dp(9));
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.rightMargin = dp(8);
        row.addView(cancelBtn, cLp);

        TextView okBtn = new TextView(this);
        okBtn.setText("Confirm");
        okBtn.setTextColor(Color.WHITE);
        okBtn.setTextSize(13.5f);
        okBtn.setTypeface(null, Typeface.BOLD);
        okBtn.setBackground(roundRect(COL_WARN, 0, 12));
        okBtn.setPadding(dp(18), dp(9), dp(18), dp(9));
        okBtn.setOnClickListener(v -> {
            dlg.dismiss();
            onConfirm.run();
        });
        row.addView(okBtn);
        box.addView(row);

        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(roundRect(Color.TRANSPARENT, 0, 18));
        }
        dlg.show();
    }

    private void showPowerDialog() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(8));

        long rem = DropLaneService.shutdownAtMs - System.currentTimeMillis();
        LinearLayout statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.HORIZONTAL);
        statusBox.setGravity(Gravity.CENTER_VERTICAL);
        statusBox.setBackground(roundRect(rem > 0 ? COL_WARN_SOFT : COL_BG, rem > 0 ? COL_WARN : COL_BORDER, 12));
        statusBox.setPadding(dp(12), dp(10), dp(12), dp(10));

        dialogShutdownStatus = new TextView(this);
        dialogShutdownStatus.setText(rem > 0 ? ("Auto-Shutdown ON • " + fmtCountdown(rem)) : "Auto-Shutdown OFF");
        dialogShutdownStatus.setTextSize(13.5f);
        dialogShutdownStatus.setTypeface(null, Typeface.BOLD);
        dialogShutdownStatus.setTextColor(COL_TEXT);
        statusBox.addView(dialogShutdownStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button cancelTimerBtn = new Button(this);
        cancelTimerBtn.setText("Cancel");
        cancelTimerBtn.setAllCaps(false);
        cancelTimerBtn.setTextSize(12);
        cancelTimerBtn.setVisibility(rem > 0 ? View.VISIBLE : View.GONE);
        statusBox.addView(cancelTimerBtn);
        root.addView(statusBox);

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrLp.topMargin = dp(10);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        String awakeLbl = DropLaneService.pcKeepAwake ? "☕ Awake: ON" : "☕ Keep Awake";
        String awakeAct = DropLaneService.pcKeepAwake ? "keep_awake_off" : "keep_awake_on";
        String[][][] groups = new String[][][]{
            {{"🔒 Lock PC", "lock"}, {"🌙 Sleep", "sleep"}},
            {{"💤 Hibernate", "hibernate"}, {"🖥 Screen Off", "monitor_off"}},
            {{awakeLbl, awakeAct}},
            {{"🔄 Restart Now", "restart_now"}, {"⏻ Shut Down", "shutdown_now"}}
        };
        for (int g = 0; g < groups.length; g++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            boolean isDangerRow = g == groups.length - 1;
            for (int i = 0; i < groups[g].length; i++) {
                final String lblTxt = groups[g][i][0];
                final String actKey = groups[g][i][1];
                final boolean needsConfirm = "shutdown_now".equals(actKey) || "restart_now".equals(actKey) || "hibernate".equals(actKey);
                Button b = new Button(this);
                b.setText(lblTxt);
                b.setAllCaps(false);
                b.setTextSize(12.5f);
                b.setTypeface(null, Typeface.BOLD);
                b.setStateListAnimator(null);
                if (isDangerRow && i == 1) {
                    b.setBackground(roundRect(Color.parseColor("#FEE2E2"), Color.parseColor("#FCA5A5"), 10));
                    b.setTextColor(Color.parseColor("#B91C1C"));
                } else if (isDangerRow && i == 0) {
                    b.setBackground(roundRect(COL_WARN_SOFT, COL_WARN, 10));
                    b.setTextColor(COL_WARN);
                } else if ("keep_awake_off".equals(actKey)) {
                    b.setBackground(roundRect(COL_ACCENT, 0, 10));
                    b.setTextColor(Color.WHITE);
                } else {
                    b.setBackground(roundRect(COL_BG, COL_BORDER, 10));
                    b.setTextColor(COL_TEXT);
                }
                b.setOnClickListener(v -> {
                    Runnable runAct = () -> {
                        DropLaneService s = DropLaneService.getInstance();
                        if (s != null) s.sendPowerAction(actKey, 0);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                    };
                    if (needsConfirm) {
                        showRoundedConfirmDialog("Are you sure?", "Run \"" + lblTxt + "\" on your PC?", runAct);
                    } else {
                        runAct.run();
                    }
                });
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                b.setMinHeight(dp(42));
                b.setPadding(dp(10), dp(8), dp(10), dp(8));
                if (groups[g].length > 1 && i == 0) bLp.rightMargin = dp(8);
                r.addView(b, bLp);
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (g > 0) rowLp.topMargin = dp(7);
            quickRow.addView(r, rowLp);
        }
        root.addView(quickRow, qrLp);

        TextView lbl = new TextView(this);
        lbl.setText("Schedule Timer (Minutes)");
        lbl.setTextSize(13);
        lbl.setTypeface(null, Typeface.BOLD);
        lbl.setTextColor(COL_TEXT);
        lbl.setPadding(0, dp(14), 0, dp(6));
        root.addView(lbl);

        final EditText minsEd = new EditText(this);
        minsEd.setInputType(InputType.TYPE_CLASS_NUMBER);
        minsEd.setText("15");
        minsEd.setTextColor(COL_TEXT);
        minsEd.setBackground(roundRect(COL_BG, COL_BORDER, 10));
        minsEd.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        int[] mins = {5, 10, 15, 30, 60};
        for (int m : mins) {
            TextView ch = new TextView(this);
            ch.setText(m + "m");
            ch.setTextSize(12);
            ch.setTypeface(null, Typeface.BOLD);
            ch.setTextColor(COL_ACCENT);
            ch.setGravity(Gravity.CENTER);
            ch.setBackground(roundRect(COL_ACCENT_SOFT, 0, 10));
            ch.setPadding(dp(10), dp(6), dp(10), dp(6));
            ch.setOnClickListener(v -> minsEd.setText(String.valueOf(m)));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.rightMargin = dp(6);
            presets.addView(ch, cLp);
        }
        root.addView(presets);

        LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        edLp.topMargin = dp(8);
        root.addView(minsEd, edLp);

        LinearLayout schedRow = new LinearLayout(this);
        schedRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(10);

        Button schedBtn = new Button(this);
        schedBtn.setText("Schedule Shutdown");
        schedBtn.setAllCaps(false);
        schedBtn.setTextColor(Color.WHITE);
        schedBtn.setTextSize(13.5f);
        schedBtn.setTypeface(null, Typeface.BOLD);
        schedBtn.setBackground(roundRect(COL_WARN, 0, 10));
        schedBtn.setStateListAnimator(null);
        schedBtn.setMinHeight(dp(44));
        schedBtn.setPadding(dp(14), dp(10), dp(14), dp(10));

        Button schedRestartBtn = new Button(this);
        schedRestartBtn.setText("Schedule Restart");
        schedRestartBtn.setAllCaps(false);
        schedRestartBtn.setTextColor(COL_ACCENT);
        schedRestartBtn.setTextSize(13.5f);
        schedRestartBtn.setTypeface(null, Typeface.BOLD);
        schedRestartBtn.setBackground(roundRect(COL_ACCENT_SOFT, 0, 10));
        schedRestartBtn.setStateListAnimator(null);
        schedRestartBtn.setMinHeight(dp(44));
        schedRestartBtn.setPadding(dp(14), dp(10), dp(14), dp(10));

        LinearLayout.LayoutParams sh1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sh1.bottomMargin = dp(8);
        schedRow.addView(schedBtn, sh1);
        schedRow.addView(schedRestartBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(schedRow, sbLp);

        ScrollView dlgScroll = new ScrollView(this);
        dlgScroll.addView(root);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("PC Quick Controls")
            .setView(dlgScroll)
            .setNegativeButton("Close", null)
            .create();
        dlgRef[0] = dlg;
        dlg.setOnDismissListener(d -> dialogShutdownStatus = null);

        cancelTimerBtn.setOnClickListener(v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.sendPowerAction("cancel_shutdown", 0);
            dlg.dismiss();
        });
        schedBtn.setOnClickListener(v -> {
            int val = 15;
            try { val = Integer.parseInt(minsEd.getText().toString().trim()); } catch (Exception ignored) {}
            final int fVal = Math.max(1, Math.min(360, val));
            showRoundedConfirmDialog("Are you sure?", "Schedule PC shutdown in " + fVal + " minute(s)?", () -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendPowerAction("schedule_shutdown", fVal);
                dlg.dismiss();
            });
        });
        schedRestartBtn.setOnClickListener(v -> {
            int val = 15;
            try { val = Integer.parseInt(minsEd.getText().toString().trim()); } catch (Exception ignored) {}
            val = Math.max(1, Math.min(360, val));
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.sendPowerAction("schedule_restart", val);
            dlg.dismiss();
        });
        dlg.show();
    }

    private void showConnectDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView hint = new TextView(this);
        hint.setText("Same Wi-Fi: enter PC LAN IP (e.g. 192.168.1.5).\nDifferent Wi-Fi / houses: paste the PC's Tailscale IP or Internet Invite Link (https://...trycloudflare.com/?key=...).");
        hint.setTextSize(11.5f);
        hint.setTextColor(COL_MUTED);
        hint.setPadding(0, 0, 0, dp(8));
        box.addView(hint);

        final EditText ed = new EditText(this);
        ed.setHint("LAN IP or Remote Invite Link");
        ed.setText(DropLaneService.pcUrl);
        box.addView(ed);

        LinearLayout foundWrap = new LinearLayout(this);
        foundWrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams fwLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fwLp.topMargin = dp(10);
        box.addView(foundWrap, fwLp);

        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("Connect to PC")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.setPcUrl(ed.getText().toString());
            })
            .setNeutralButton("Auto Find", null)
            .setNegativeButton("Cancel", null)
            .create();

        Runnable populateFound = () -> {
            foundWrap.removeAllViews();
            long now = System.currentTimeMillis();
            List<DropLaneService.FoundPc> live = new ArrayList<>();
            for (DropLaneService.FoundPc fp : DropLaneService.foundPcs.values()) {
                if (now - fp.lastSeenMs < 20000) live.add(fp);
            }
            if (!live.isEmpty()) {
                TextView hdr = new TextView(this);
                hdr.setText("Found PCs (Tap to connect):");
                hdr.setTextSize(12);
                hdr.setTypeface(null, Typeface.BOLD);
                hdr.setTextColor(COL_MUTED);
                hdr.setPadding(0, dp(4), 0, dp(4));
                foundWrap.addView(hdr);
                for (DropLaneService.FoundPc fp : live) {
                    TextView row = new TextView(this);
                    row.setText(fp.name + "  •  " + fp.url.replace("http://", ""));
                    row.setTextSize(13.5f);
                    row.setTypeface(null, Typeface.BOLD);
                    row.setTextColor(COL_ACCENT);
                    row.setBackground(roundRect(COL_ACCENT_SOFT, 0, 10));
                    row.setPadding(dp(12), dp(9), dp(12), dp(9));
                    row.setOnClickListener(v -> {
                        ed.setText(fp.url);
                        DropLaneService s = DropLaneService.getInstance();
                        if (s != null) s.setPcUrl(fp.url);
                        dlg.dismiss();
                    });
                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rLp.bottomMargin = dp(6);
                    foundWrap.addView(row, rLp);
                }
            }
        };

        populateFound.run();
        dlg.show();
        Button neutral = dlg.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (neutral != null) {
            neutral.setOnClickListener(v -> {
                Toast.makeText(this, "Scanning Wi-Fi...", Toast.LENGTH_SHORT).show();
                new Thread(() -> {
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null) s.discoverPcUdp();
                    runOnUiThread(() -> {
                        populateFound.run();
                        if (!DropLaneService.pcUrl.isEmpty()) ed.setText(DropLaneService.pcUrl);
                    });
                }).start();
            });
        }
    }

    private void showRenameDialog() {
        final EditText ed = new EditText(this);
        ed.setText(DropLaneService.deviceName);
        new AlertDialog.Builder(this)
            .setTitle("Phone Name")
            .setView(ed)
            .setPositiveButton("Save", (d, w) -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.setDeviceName(ed.getText().toString());
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showQuickTextDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundRect(COL_CARD, COL_BORDER, 18));
        box.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView title = new TextView(this);
        title.setText("Send Text");
        title.setTextColor(COL_TEXT);
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(12);
        box.addView(title, tLp);

        final EditText ed = new EditText(this);
        ed.setHint("Text or link for PC...");
        ed.setHintTextColor(COL_MUTED);
        ed.setTextColor(COL_TEXT);
        ed.setTextSize(14);
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        ed.setMinLines(3);
        ed.setMaxLines(8);
        ed.setGravity(Gravity.TOP | Gravity.START);
        ed.setBackground(roundRect(COL_BG, COL_BORDER, 12));
        ed.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        edLp.bottomMargin = dp(14);
        box.addView(ed, edLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        final AlertDialog dlg = new AlertDialog.Builder(this)
            .setView(box)
            .create();

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(COL_MUTED);
        cancelBtn.setTextSize(13.5f);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setBackground(roundRect(COL_BG, COL_BORDER, 12));
        cancelBtn.setPadding(dp(16), dp(9), dp(16), dp(9));
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.rightMargin = dp(8);
        btnRow.addView(cancelBtn, cLp);

        TextView sendBtn = new TextView(this);
        sendBtn.setText("Send");
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTextSize(13.5f);
        sendBtn.setTypeface(null, Typeface.BOLD);
        sendBtn.setBackground(roundRect(COL_ACCENT, 0, 12));
        sendBtn.setPadding(dp(20), dp(9), dp(20), dp(9));
        sendBtn.setOnClickListener(v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.sendChatMessage(ed.getText().toString());
            dlg.dismiss();
        });
        btnRow.addView(sendBtn);
        box.addView(btnRow);

        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(roundRect(Color.TRANSPARENT, 0, 18));
        }
        dlg.show();
    }

    private void pasteToPc() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence txt = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (txt != null && txt.length() > 0) {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) {
                    s.sendChatMessage(txt.toString());
                } else {
                    DropLaneService.savePendingText(this, txt.toString());
                    Toast.makeText(this, "PC offline — saved to send later", Toast.LENGTH_SHORT).show();
                    refreshUi();
                }
                return;
            }
        }
        Toast.makeText(this, "Clipboard empty", Toast.LENGTH_SHORT).show();
    }

    private static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    private static String fmtSpeed(long bps) {
        if (bps <= 0) return "";
        return fmtBytes(bps) + "/s";
    }

    private static class IconBadgeView extends View {
        private final String kind;
        private final Paint fillBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillFg = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconBadgeView(Context ctx, String kind, int fgColor, int bgColor) {
            super(ctx);
            this.kind = kind;
            fillBg.setStyle(Paint.Style.FILL);
            fillBg.setColor(bgColor);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setColor(fgColor);
            fillFg.setStyle(Paint.Style.FILL);
            fillFg.setColor(fgColor);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            float s = Math.min(w, h);
            float cx = w / 2f;
            float cy = h / 2f;
            c.drawCircle(cx, cy, s / 2f, fillBg);
            stroke.setStrokeWidth(Math.max(2f, s * 0.068f));

            if ("files".equals(kind)) {
                Path p = new Path();
                p.moveTo(cx - s * 0.19f, cy - s * 0.24f);
                p.lineTo(cx + s * 0.07f, cy - s * 0.24f);
                p.lineTo(cx + s * 0.19f, cy - s * 0.12f);
                p.lineTo(cx + s * 0.19f, cy + s * 0.24f);
                p.lineTo(cx - s * 0.19f, cy + s * 0.24f);
                p.close();
                c.drawPath(p, stroke);
                c.drawLine(cx - s * 0.10f, cy + s * 0.02f, cx + s * 0.10f, cy + s * 0.02f, stroke);
                c.drawLine(cx - s * 0.10f, cy + s * 0.13f, cx + s * 0.10f, cy + s * 0.13f, stroke);
            } else if ("media".equals(kind)) {
                RectF r = new RectF(cx - s * 0.23f, cy - s * 0.19f, cx + s * 0.23f, cy + s * 0.19f);
                c.drawRoundRect(r, s * 0.07f, s * 0.07f, stroke);
                c.drawCircle(cx - s * 0.10f, cy - s * 0.06f, s * 0.04f, fillFg);
                Path m = new Path();
                m.moveTo(cx - s * 0.18f, cy + s * 0.13f);
                m.lineTo(cx - s * 0.04f, cy);
                m.lineTo(cx + s * 0.05f, cy + s * 0.09f);
                m.lineTo(cx + s * 0.13f, cy + s * 0.02f);
                m.lineTo(cx + s * 0.19f, cy + s * 0.13f);
                c.drawPath(m, stroke);
            } else if ("photo".equals(kind)) {
                RectF r = new RectF(cx - s * 0.24f, cy - s * 0.14f, cx + s * 0.24f, cy + s * 0.20f);
                c.drawRoundRect(r, s * 0.08f, s * 0.08f, stroke);
                c.drawLine(cx - s * 0.09f, cy - s * 0.19f, cx + s * 0.09f, cy - s * 0.19f, stroke);
                c.drawCircle(cx, cy + s * 0.03f, s * 0.09f, stroke);
            } else if ("text".equals(kind)) {
                RectF r = new RectF(cx - s * 0.23f, cy - s * 0.20f, cx + s * 0.23f, cy + s * 0.14f);
                c.drawRoundRect(r, s * 0.09f, s * 0.09f, stroke);
                c.drawLine(cx - s * 0.12f, cy - s * 0.07f, cx + s * 0.12f, cy - s * 0.07f, stroke);
                c.drawLine(cx - s * 0.12f, cy + s * 0.04f, cx + s * 0.05f, cy + s * 0.04f, stroke);
                Path tail = new Path();
                tail.moveTo(cx - s * 0.10f, cy + s * 0.14f);
                tail.lineTo(cx - s * 0.16f, cy + s * 0.24f);
                tail.lineTo(cx + s * 0.01f, cy + s * 0.14f);
                c.drawPath(tail, stroke);
            } else if ("clip".equals(kind)) {
                RectF r = new RectF(cx - s * 0.19f, cy - s * 0.19f, cx + s * 0.19f, cy + s * 0.24f);
                c.drawRoundRect(r, s * 0.07f, s * 0.07f, stroke);
                RectF top = new RectF(cx - s * 0.09f, cy - s * 0.25f, cx + s * 0.09f, cy - s * 0.14f);
                c.drawRoundRect(top, s * 0.04f, s * 0.04f, stroke);
                c.drawLine(cx - s * 0.09f, cy + s * 0.02f, cx + s * 0.09f, cy + s * 0.02f, stroke);
                c.drawLine(cx - s * 0.09f, cy + s * 0.12f, cx + s * 0.06f, cy + s * 0.12f, stroke);
            } else if ("power".equals(kind)) {
                RectF arc = new RectF(cx - s * 0.19f, cy - s * 0.16f, cx + s * 0.19f, cy + s * 0.22f);
                c.drawArc(arc, -55f, 290f, false, stroke);
                c.drawLine(cx, cy - s * 0.25f, cx, cy - s * 0.02f, stroke);
            } else if ("pc".equals(kind)) {
                RectF mon = new RectF(cx - s * 0.24f, cy - s * 0.19f, cx + s * 0.24f, cy + s * 0.11f);
                c.drawRoundRect(mon, s * 0.06f, s * 0.06f, stroke);
                c.drawLine(cx, cy + s * 0.11f, cx, cy + s * 0.21f, stroke);
                c.drawLine(cx - s * 0.13f, cy + s * 0.21f, cx + s * 0.13f, cy + s * 0.21f, stroke);
            } else if ("speaker".equals(kind)) {
                Path sp = new Path();
                sp.moveTo(cx - s * 0.20f, cy - s * 0.08f);
                sp.lineTo(cx - s * 0.09f, cy - s * 0.08f);
                sp.lineTo(cx + s * 0.04f, cy - s * 0.20f);
                sp.lineTo(cx + s * 0.04f, cy + s * 0.20f);
                sp.lineTo(cx - s * 0.09f, cy + s * 0.08f);
                sp.lineTo(cx - s * 0.20f, cy + s * 0.08f);
                sp.close();
                c.drawPath(sp, stroke);
                RectF w1 = new RectF(cx + s * 0.05f, cy - s * 0.11f, cx + s * 0.15f, cy + s * 0.11f);
                c.drawArc(w1, -55f, 110f, false, stroke);
                RectF w2 = new RectF(cx + s * 0.05f, cy - s * 0.20f, cx + s * 0.23f, cy + s * 0.20f);
                c.drawArc(w2, -55f, 110f, false, stroke);
            } else if ("mic".equals(kind)) {
                RectF cap = new RectF(cx - s * 0.09f, cy - s * 0.24f, cx + s * 0.09f, cy + s * 0.04f);
                c.drawRoundRect(cap, s * 0.09f, s * 0.09f, stroke);
                RectF u = new RectF(cx - s * 0.17f, cy - s * 0.10f, cx + s * 0.17f, cy + s * 0.12f);
                c.drawArc(u, 0f, 180f, false, stroke);
                c.drawLine(cx, cy + s * 0.12f, cx, cy + s * 0.22f, stroke);
                c.drawLine(cx - s * 0.10f, cy + s * 0.22f, cx + s * 0.10f, cy + s * 0.22f, stroke);
            } else {
                // "attach" paperclip
                RectF r1 = new RectF(cx - s * 0.12f, cy - s * 0.22f, cx + s * 0.12f, cy + s * 0.18f);
                c.drawRoundRect(r1, s * 0.12f, s * 0.12f, stroke);
                RectF r2 = new RectF(cx - s * 0.05f, cy - s * 0.12f, cx + s * 0.06f, cy + s * 0.10f);
                c.drawRoundRect(r2, s * 0.05f, s * 0.05f, stroke);
            }
        }
    }
}
