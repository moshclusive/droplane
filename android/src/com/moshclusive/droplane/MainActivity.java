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
    private boolean recvSelectMode = false;
    private final java.util.LinkedHashSet<String> recvSelectedPaths = new java.util.LinkedHashSet<>();
    private TextView stopRingBanner;
    private FrameLayout contentHost;
    private Button navSend, navRecv, navChat, navRules;
    private ScrollView sendView, recvView, rulesView;
    private LinearLayout sendBody, recvBody, chatFeed, chatPinnedBar, rulesBody;
    private EditText rulesDirInput, ruleExtInput, ruleFolderInput;
    private String rulesRenderedSig = "";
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
        if (n == null || n.trim().isEmpty() || "Searching PC...".equals(n.trim())) {
            String u = DropLaneService.pcUrl;
            if (u != null && !u.isEmpty()) {
                try {
                    String host = new URL(u).getHost();
                    if (host != null && !host.isEmpty()) return host;
                } catch (Exception ignored) {}
            }
            return "PC";
        }
        return n.trim();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ensureServiceStarted();

        requestBasicPermissions();
        buildRootUi();
        handleIncomingIntent(getIntent());
        refreshUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (DropLaneService.getInstance() == null) ensureServiceStarted();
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
        if (!req.isEmpty()) requestPermissions(req.toArray(new String[0]), REQ_PERM);
        maybePromptBatteryOptimizationOnce();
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
            String txt = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (txt != null && !txt.trim().isEmpty()) {
                DropLaneService svc = DropLaneService.getInstance();
                if (svc != null) svc.sendChatMessage(txt);
                Toast.makeText(this, "Sent text to PC", Toast.LENGTH_SHORT).show();
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(act)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (!uris.isEmpty()) {
            activeTab = "send";
            DropLaneService svc = DropLaneService.getInstance();
            if (svc != null) svc.enqueueUris(uris);
            else {
                contentHost.postDelayed(() -> {
                    DropLaneService s2 = DropLaneService.getInstance();
                    if (s2 != null) s2.enqueueUris(uris);
                }, 400);
            }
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

        TextView btnConn = new TextView(this);
        btnConn.setText("Connect PC");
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
        rulesView = buildRulesView();

        contentHost.addView(sendView);
        contentHost.addView(recvView);
        contentHost.addView(chatView);
        contentHost.addView(rulesView);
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
        navRules = makeNavBtn("Rules", v -> switchTab("rules"));
        navBar.addView(navSend, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navRecv, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navChat, new LinearLayout.LayoutParams(0, dp(42), 1f));
        navBar.addView(navRules, new LinearLayout.LayoutParams(0, dp(42), 1f));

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
        if ("rules".equals(t)) {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.refreshInfoNow();
        }
        refreshUi();
    }

    private ScrollView buildRulesView() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        rulesBody = new LinearLayout(this);
        rulesBody.setOrientation(LinearLayout.VERTICAL);
        rulesBody.setPadding(dp(16), dp(16), dp(16), dp(24));
        sv.addView(rulesBody);
        return sv;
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
        styleNavBtn(navRules, "rules".equals(activeTab));

        sendView.setVisibility("send".equals(activeTab) ? View.VISIBLE : View.GONE);
        recvView.setVisibility("receive".equals(activeTab) ? View.VISIBLE : View.GONE);
        chatView.setVisibility("chat".equals(activeTab) ? View.VISIBLE : View.GONE);
        rulesView.setVisibility("rules".equals(activeTab) ? View.VISIBLE : View.GONE);

        if ("send".equals(activeTab)) renderSendTab();
        else if ("receive".equals(activeTab)) renderReceiveTab();
        else if ("rules".equals(activeTab)) renderRulesTab();
        else renderChatTab();
    }

    private void styleNavBtn(Button b, boolean active) {
        b.setBackground(roundRect(active ? COL_ACCENT_SOFT : Color.TRANSPARENT, 0, 14));
        b.setTextColor(active ? COL_ACCENT : COL_MUTED);
    }

    private void renderSendTab() {
        sendBody.removeAllViews();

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

        // Connected PC status card
        LinearLayout pcCard = new LinearLayout(this);
        pcCard.setOrientation(LinearLayout.HORIZONTAL);
        pcCard.setGravity(Gravity.CENTER_VERTICAL);
        pcCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));
        pcCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pcLp.topMargin = dp(12);

        IconBadgeView pcBadge = new IconBadgeView(this, "pc", COL_ACCENT, COL_ACCENT_SOFT);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        pbLp.rightMargin = dp(12);
        pcCard.addView(pcBadge, pbLp);

        LinearLayout pcInfo = new LinearLayout(this);
        pcInfo.setOrientation(LinearLayout.VERTICAL);
        TextView pcT = new TextView(this);
        pcT.setText(DropLaneService.connected ? safePcName() : (DropLaneService.pcUrl.isEmpty() ? "No PC connected" : DropLaneService.pcUrl.replace("http://", "")));
        pcT.setTextColor(COL_TEXT);
        pcT.setTextSize(15);
        pcT.setTypeface(null, Typeface.BOLD);
        pcInfo.addView(pcT);

        TextView pcS = new TextView(this);
        pcS.setText(DropLaneService.connected ? "Online • Ready (Port 4747)" : "Tap Connect PC to link");
        pcS.setTextColor(DropLaneService.connected ? COL_ACCENT : COL_MUTED);
        pcS.setTextSize(12);
        pcInfo.addView(pcS);
        pcCard.addView(pcInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBody.addView(pcCard, pcLp);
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
        pauseBtn.setText(paused ? "▶ Resume Receiving" : "⏸ Pause Receiving");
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

        // 2. Organized Preferences Card
        TextView prefHead = new TextView(this);
        prefHead.setText("PREFERENCES");
        prefHead.setTextColor(COL_MUTED);
        prefHead.setTextSize(11);
        prefHead.setTypeface(null, Typeface.BOLD);
        prefHead.setPadding(dp(4), dp(16), 0, dp(6));
        recvBody.addView(prefHead);

        LinearLayout prefCard = new LinearLayout(this);
        prefCard.setOrientation(LinearLayout.VERTICAL);
        prefCard.setBackground(roundRect(COL_CARD, COL_BORDER, 16));

        boolean keepBg = getSharedPreferences("droplane", MODE_PRIVATE).getBoolean("keep_bg_active", false);
        prefCard.addView(makePrefRow(
            "Keep Active in Background",
            keepBg ? "Instant PC sends even when app is closed" : "Battery-saver • Receives queued files when opened",
            keepBg ? "ON" : "OFF",
            keepBg,
            v -> {
                boolean next = !getSharedPreferences("droplane", MODE_PRIVATE).getBoolean("keep_bg_active", false);
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) {
                    s.setKeepBgActive(next);
                } else {
                    getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("keep_bg_active", next).apply();
                    DropLaneService.keepBgActive = next;
                }
                Toast.makeText(this, next ? "Background receive ON" : "Battery-saver mode ON", Toast.LENGTH_SHORT).show();
                renderReceiveTab();
            }
        ));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean camOn = DropLaneService.autoCameraSync;
        prefCard.addView(makePrefRow("Cam Sync", "Auto-send new camera photos to PC", camOn ? "ON" : "OFF", camOn, v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAutoCameraSync(!DropLaneService.autoCameraSync);
        }));
        prefCard.addView(makeDivider(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        boolean autoU = DropLaneService.autoOpenLinks;
        prefCard.addView(makePrefRow("Auto-Open Links", "Open received links automatically", autoU ? "ON" : "OFF", autoU, v -> {
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.setAutoOpenLinks(!DropLaneService.autoOpenLinks);
        }));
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
        recvBody.addView(prefCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3. Saved Files Card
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

    private TextView rulesLabel(String text, float size, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private void renderRulesTab() {
        String sig = (DropLaneService.pcSaveDir == null ? "" : DropLaneService.pcSaveDir)
            + "|" + String.valueOf(DropLaneService.folderRules);
        if (sig.equals(rulesRenderedSig) && rulesBody.getChildCount() > 0) return;
        rulesRenderedSig = sig;
        rulesBody.removeAllViews();

        rulesBody.addView(rulesLabel("Folder Rules & Save Location", 20, COL_TEXT, true));
        TextView sub = rulesLabel("Set these directly from your phone — they apply on the PC.", 12.5f, COL_MUTED, false);
        sub.setPadding(0, dp(4), 0, dp(12));
        rulesBody.addView(sub);

        LinearLayout dirCard = new LinearLayout(this);
        dirCard.setOrientation(LinearLayout.VERTICAL);
        dirCard.setBackground(roundRect(COL_CARD, COL_BORDER, 14));
        dirCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        dirCard.addView(rulesLabel("Save Location on PC", 14, COL_TEXT, true));
        TextView dirHint = rulesLabel("Where files sent from this phone are saved on your PC", 11.5f, COL_MUTED, false);
        dirHint.setPadding(0, dp(2), 0, dp(8));
        dirCard.addView(dirHint);
        rulesDirInput = new EditText(this);
        rulesDirInput.setText(DropLaneService.pcSaveDir == null ? "" : DropLaneService.pcSaveDir);
        rulesDirInput.setHint("e.g. C:\\Users\\You\\Downloads\\DropLane");
        rulesDirInput.setTextColor(COL_TEXT);
        rulesDirInput.setHintTextColor(COL_MUTED);
        rulesDirInput.setTextSize(13);
        rulesDirInput.setSingleLine(true);
        rulesDirInput.setBackground(roundRect(COL_BG, COL_BORDER, 10));
        rulesDirInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        dirCard.addView(rulesDirInput);
        Button setDirBtn = new Button(this);
        setDirBtn.setText("Set Location");
        setDirBtn.setAllCaps(false);
        setDirBtn.setTextColor(Color.WHITE);
        setDirBtn.setTypeface(null, Typeface.BOLD);
        setDirBtn.setStateListAnimator(null);
        setDirBtn.setBackground(roundRect(COL_ACCENT, 0, 12));
        setDirBtn.setOnClickListener(v -> {
            String dir = rulesDirInput.getText().toString().trim();
            if (dir.isEmpty()) {
                Toast.makeText(this, "Enter a save location", Toast.LENGTH_SHORT).show();
                return;
            }
            DropLaneService s = DropLaneService.getInstance();
            if (s == null) { Toast.makeText(this, "Reconnecting...", Toast.LENGTH_SHORT).show(); return; }
            s.savePhoneSettings(dir, null);
        });
        LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        sdLp.topMargin = dp(10);
        dirCard.addView(setDirBtn, sdLp);
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dcLp.bottomMargin = dp(12);
        rulesBody.addView(dirCard, dcLp);

        LinearLayout rulesCard = new LinearLayout(this);
        rulesCard.setOrientation(LinearLayout.VERTICAL);
        rulesCard.setBackground(roundRect(COL_CARD, COL_BORDER, 14));
        rulesCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        rulesCard.addView(rulesLabel("Custom Folder Rules", 14, COL_TEXT, true));
        TextView ruleHint = rulesLabel("e.g. pdf → Documents, apk → Apps, mp4 → Videos", 11.5f, COL_MUTED, false);
        ruleHint.setPadding(0, dp(2), 0, dp(8));
        rulesCard.addView(ruleHint);

        JSONArray rules = DropLaneService.folderRules != null ? DropLaneService.folderRules : new JSONArray();
        if (rules.length() == 0) {
            rulesCard.addView(rulesLabel("No custom rules yet. Add one below.", 12, COL_MUTED, false));
        }
        for (int i = 0; i < rules.length(); i++) {
            final int idx = i;
            JSONObject r = rules.optJSONObject(i);
            if (r == null) continue;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(4), 0, dp(4));
            TextView chip = rulesLabel("." + r.optString("ext") + "  →  " + r.optString("folder"), 13, COL_ACCENT, true);
            chip.setBackground(roundRect(COL_ACCENT_SOFT, 0, 10));
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            row.addView(chip, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView rm = rulesLabel("✕", 14, Color.parseColor("#DC2626"), true);
            rm.setPadding(dp(12), dp(6), dp(4), dp(6));
            rm.setOnClickListener(v -> {
                try {
                    JSONArray next = new JSONArray();
                    for (int j = 0; j < rules.length(); j++) {
                        if (j == idx) continue;
                        JSONObject o = rules.optJSONObject(j);
                        if (o != null) next.put(o);
                    }
                    DropLaneService s = DropLaneService.getInstance();
                    if (s != null) s.savePhoneSettings(null, next);
                } catch (Exception ignored) {}
            });
            row.addView(rm);
            rulesCard.addView(row);
        }

        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(8);
        ruleExtInput = new EditText(this);
        ruleExtInput.setHint("ext (pdf)");
        ruleExtInput.setTextColor(COL_TEXT);
        ruleExtInput.setHintTextColor(COL_MUTED);
        ruleExtInput.setTextSize(12.5f);
        ruleExtInput.setSingleLine(true);
        ruleExtInput.setBackground(roundRect(COL_BG, COL_BORDER, 10));
        ruleExtInput.setPadding(dp(8), dp(6), dp(8), dp(6));
        addRow.addView(ruleExtInput, new LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT));
        ruleFolderInput = new EditText(this);
        ruleFolderInput.setHint("Folder name");
        ruleFolderInput.setTextColor(COL_TEXT);
        ruleFolderInput.setHintTextColor(COL_MUTED);
        ruleFolderInput.setTextSize(12.5f);
        ruleFolderInput.setSingleLine(true);
        ruleFolderInput.setBackground(roundRect(COL_BG, COL_BORDER, 10));
        ruleFolderInput.setPadding(dp(8), dp(6), dp(8), dp(6));
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fLp.leftMargin = dp(6);
        fLp.rightMargin = dp(6);
        addRow.addView(ruleFolderInput, fLp);
        Button addBtn = new Button(this);
        addBtn.setText("+ Add");
        addBtn.setAllCaps(false);
        addBtn.setTextSize(12);
        addBtn.setTextColor(COL_ACCENT);
        addBtn.setTypeface(null, Typeface.BOLD);
        addBtn.setStateListAnimator(null);
        addBtn.setBackground(roundRect(COL_ACCENT_SOFT, 0, 12));
        addBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        addBtn.setOnClickListener(v -> {
            String ext = ruleExtInput.getText().toString().trim().replace(".", "").toLowerCase();
            String folder = ruleFolderInput.getText().toString().trim();
            if (ext.isEmpty() || folder.isEmpty()) {
                Toast.makeText(this, "Enter extension and folder name", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                JSONArray next = new JSONArray();
                JSONArray cur = DropLaneService.folderRules != null ? DropLaneService.folderRules : new JSONArray();
                for (int j = 0; j < cur.length(); j++) {
                    JSONObject o = cur.optJSONObject(j);
                    if (o != null) next.put(o);
                }
                JSONObject nr = new JSONObject();
                nr.put("ext", ext);
                nr.put("folder", folder);
                next.put(nr);
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.savePhoneSettings(null, next);
            } catch (Exception ignored) {}
        });
        addRow.addView(addBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        rulesCard.addView(addRow, arLp);

        Button presetBtn = new Button(this);
        presetBtn.setText("Use Smart Folder Presets");
        presetBtn.setAllCaps(false);
        presetBtn.setTextSize(12.5f);
        presetBtn.setTextColor(COL_ACCENT);
        presetBtn.setTypeface(null, Typeface.BOLD);
        presetBtn.setStateListAnimator(null);
        presetBtn.setBackground(roundRect(COL_BG, COL_BORDER, 12));
        presetBtn.setOnClickListener(v -> {
            try {
                String[][] preset = {
                    {"jpg", "Photos"}, {"jpeg", "Photos"}, {"png", "Photos"},
                    {"mp4", "Videos"}, {"mkv", "Videos"},
                    {"pdf", "Documents"}, {"docx", "Documents"}, {"txt", "Documents"},
                    {"mp3", "Audio"}, {"apk", "Apps"}, {"zip", "Archives"}
                };
                JSONArray next = new JSONArray();
                for (String[] p : preset) {
                    JSONObject o = new JSONObject();
                    o.put("ext", p[0]);
                    o.put("folder", p[1]);
                    next.put(o);
                }
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.savePhoneSettings(null, next);
            } catch (Exception ignored) {}
        });
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        pbLp.topMargin = dp(10);
        rulesCard.addView(presetBtn, pbLp);
        rulesBody.addView(rulesCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < fileName.length()) {
                String ext = fileName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            }
        }
        if (mime == null && uri != null && uri.getLastPathSegment() != null) {
            String seg = uri.getLastPathSegment();
            int dot = seg.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < seg.length()) {
                String ext = seg.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            }
        }
        return (mime != null && !mime.isEmpty()) ? mime : "*/*";
    }

    private void openContentUri(String uriStr, String fileName) {
        Uri u = Uri.parse(uriStr);
        String mime = resolveMimeType(u, fileName);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(u, mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            i.setClipData(android.content.ClipData.newRawUri("file", u));
        } catch (Exception ignored) {}
        try {
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent chooser = new Intent(Intent.ACTION_VIEW);
                chooser.setDataAndType(u, "*/*");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(Intent.createChooser(chooser, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e2) {
                Toast.makeText(this, "No app found to open " + (fileName != null ? fileName : "file"), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void openFolderContaining(File f) {
        File dir = f != null ? f.getParentFile() : null;
        if (dir == null) dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
        openFolder(dir);
    }

    private void openFolder(File dir) {
        String rel = "";
        try {
            File ext = Environment.getExternalStorageDirectory();
            rel = dir.getCanonicalPath();
            String extPath = ext.getCanonicalPath();
            if (rel.startsWith(extPath)) {
                rel = rel.substring(extPath.length());
                while (rel.startsWith("/") || rel.startsWith("\\")) rel = rel.substring(1);
            }
        } catch (Exception ignored) {
            rel = "Download/DropLane";
        }
        String docId = "primary:" + rel.replace('\\', '/');
        Uri docUri = Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode(docId));
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(docUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        } catch (Exception ignored) {}
        // Safe fallback 1: Downloads app / system file manager
        try {
            Intent dl = new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS);
            dl.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(dl);
            return;
        } catch (Exception ignored) {}
        // Safe fallback 2: Open Files app at directory URI if supported
        try {
            Intent tree = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            tree.putExtra("android.provider.extra.INITIAL_URI", docUri);
            tree.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(tree);
            return;
        } catch (Exception ignored) {}
        Toast.makeText(this, "Folder: " + dir.getAbsolutePath(), Toast.LENGTH_LONG).show();
    }

    private void openLocalFile(File f) {
        if (!f.exists()) {
            Toast.makeText(this, "File not found: " + f.getName(), Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Uri u = DropLaneFileProvider.uriForFile(f);
            String mime = resolveMimeType(u, f.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                i.setClipData(android.content.ClipData.newRawUri("file", u));
            } catch (Exception ignored) {}
            startActivity(i);
        } catch (Exception e) {
            try {
                Uri u = DropLaneFileProvider.uriForFile(f);
                Intent chooser = new Intent(Intent.ACTION_VIEW);
                chooser.setDataAndType(u, "*/*");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(Intent.createChooser(chooser, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e2) {
                Toast.makeText(this, "Saved in Downloads/DropLane/" + f.getName(), Toast.LENGTH_LONG).show();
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
                final boolean needsConfirm = "shutdown_now".equals(actKey) || "restart_now".equals(actKey);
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
                        new AlertDialog.Builder(this)
                            .setTitle("Confirm action")
                            .setMessage("Run \"" + lblTxt + "\" on your PC?")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Yes", (dd, ww) -> runAct.run())
                            .show();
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
            val = Math.max(1, Math.min(360, val));
            DropLaneService s = DropLaneService.getInstance();
            if (s != null) s.sendPowerAction("schedule_shutdown", val);
            dlg.dismiss();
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
        final EditText ed = new EditText(this);
        ed.setHint("Text or link for PC...");
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        ed.setMinLines(3);
        ed.setMaxLines(8);
        ed.setGravity(Gravity.TOP | Gravity.START);
        new AlertDialog.Builder(this)
            .setTitle("Send Text")
            .setView(ed)
            .setPositiveButton("Send", (d, w) -> {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendChatMessage(ed.getText().toString());
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void pasteToPc() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence txt = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (txt != null && txt.length() > 0) {
                DropLaneService s = DropLaneService.getInstance();
                if (s != null) s.sendChatMessage(txt.toString());
                Toast.makeText(this, "Sent to Chat", Toast.LENGTH_SHORT).show();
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
