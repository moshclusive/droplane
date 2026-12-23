package com.moshclusive.droplane;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.MediaScannerConnection;
import android.media.RingtoneManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.RemoteViews;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DropLaneService extends Service {
    public static final String ACTION_STATE = "com.moshclusive.droplane.STATE";
    public static final String ACTION_TOAST = "com.moshclusive.droplane.TOAST";
    public static final String ACTION_STOP_AUDIO = "com.moshclusive.droplane.STOP_AUDIO";
    public static final String ACTION_SEND_CLIP_URL = "com.moshclusive.droplane.ACTION_SEND_CLIP_URL";
    public static final String CH_ID = "droplane_bg";
    public static final String CH_AUDIO = "droplane_audio";
    public static final String CH_BATTERY = "droplane_battery";
    public static final String CH_LINK_POPUP = "droplane_link_popup";
    private static final int NOTIF_LINK_POPUP_ID = 205;
    private static final String OUTBOX_FILE_NAME = "pending_outbox.json";
    private static final String OUTBOX_FILES_DIR = "outbox_files";
    private static final Object OUTBOX_LOCK = new Object();
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"'\\)]+");
    public static final int PHONE_SERVER_PORT = 4748;
    public static final int UDP_DISCOVER_PORT = 4749;
    public static final int UDP_PHONE_LISTEN_PORT = 4750;
    public static final int UDP_BEACON_LISTEN_PORT = 4751;
    public static final int AUDIO_OUT_PORT = 4752;
    public static final int AUDIO_SAMPLE_RATE = 32000;

    public static class FoundPc {
        public String pcId;
        public String name;
        public String url;
        public long lastSeenMs;
    }

    public static class TransferEntry {
        public String id;
        public String name;
        public long size;
        public long loaded;
        public long speedBps;
        public String status;
        public String localPath;
    }

    public static class ChatEntry {
        public String id;
        public String text;
        public String senderName;
        public String senderType;
        public long ts;
        public String kind;
        public String mediaUrl;
        public String mediaName;
        public boolean pinned;
    }

    public static class UploadJob {
        public final Uri uri;
        public final boolean autoPhoto;
        public UploadJob(Uri uri, boolean autoPhoto) { this.uri = uri; this.autoPhoto = autoPhoto; }
    }

    public static volatile String pcUrl = "";
    public static volatile String pcName = "";
    public static volatile boolean connected = false;
    public static volatile boolean waitingApproval = false;
    public static volatile String lastError = "";
    public static volatile long lastErrorTs = 0L;
    public static volatile String authToken = "";
    public static volatile String deviceId = "";
    public static volatile String deviceName = "";
    public static volatile boolean pausedReceive = false;
    public static volatile boolean autoOpenLinks = false;
    public static volatile boolean detectCopiedLinks = true;
    public static volatile String lastDetectedClip = "";
    public static volatile boolean isRinging = false;
    public static volatile long lastSeenChatTs = 0;
    public static volatile long shutdownAtMs = 0;
    public static volatile boolean autoCameraSync = false;
    public static volatile boolean keepBgActive = false;
    public static volatile boolean allowBrowseFiles = true;
    public static volatile boolean allowSmsToPc = true;
    public static volatile boolean allowNotifsToPc = true;
    public static volatile boolean allowContactsSync = true;
    public static volatile boolean pcSpeakerOnPhone = false;
    public static volatile int audioBufferMode = 1; // 0 = Low (~120ms), 1 = Smooth (~260ms), 2 = Ultra (~480ms)
    public static volatile int pcVolumePct = 50;
    public static volatile boolean pcVolumeMuted = false;
    public static volatile int phoneAudioVolPct = 100;
    public static volatile boolean phoneAudioMuted = false;
    public static volatile boolean pcKeepAwake = false;
    public static volatile String pcSaveDir = "";
    public static volatile JSONArray folderRules = new JSONArray();
    public static final List<TransferEntry> recentReceived = Collections.synchronizedList(new ArrayList<>());

    public static final java.util.Map<String, FoundPc> foundPcs = new java.util.concurrent.ConcurrentHashMap<>();
    public static final List<TransferEntry> sendList = Collections.synchronizedList(new ArrayList<>());
    public static final List<TransferEntry> recvList = Collections.synchronizedList(new ArrayList<>());
    public static final List<ChatEntry> chatList = Collections.synchronizedList(new ArrayList<>());

    private static DropLaneService instance;
    private volatile boolean running = true;
    private HttpURLConnection activeSseConn;
    private ServerSocket phoneServer;
    private MediaPlayer ringPlayer;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock audioWifiLock;
    private PowerManager.WakeLock audioWakeLock;
    private WifiManager.WifiLock transferWifiLock;
    private PowerManager.WakeLock transferWakeLock;
    private WifiManager.WifiLock idleWifiLock;
    private ContentObserver cameraObserver;
    private ContentObserver smsObserver;
    private BroadcastReceiver batteryReceiver;
    private final Handler bgHandler = new Handler(Looper.getMainLooper());
    private long bootEpochSec = 0;
    private volatile long autoCameraSinceSec = 0;
    private volatile boolean cameraPollStarted = false;
    private volatile boolean batteryLowShown = false;
    private volatile int lastBattPct = -1;
    private volatile boolean lastBattChg = false;
    private volatile long lastBattSentMs = 0;
    private final java.util.Set<Long> syncedPhotoIds = Collections.synchronizedSet(new java.util.HashSet<>());
    private final java.util.Set<String> downloadedOfferIds = Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Set<String> ownClipTexts = Collections.synchronizedSet(new java.util.HashSet<>());
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private final AtomicBoolean outboxFlushing = new AtomicBoolean(false);
    private volatile int prevAlarmVolume = -1;
    private Thread speakerThread;
    private volatile AudioTrack activeAudioTrack;
    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private final Runnable smsSyncDebounced = () -> ioPool.execute(this::syncAllSmsMessages);
    private final LinkedBlockingQueue<UploadJob> uploadQueue = new LinkedBlockingQueue<>();
    private final Object notifyThrottleLock = new Object();
    private long lastUiNotifyMs = 0;

    public static DropLaneService getInstance() { return instance; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        SharedPreferences sp = getSharedPreferences("droplane", MODE_PRIVATE);
        deviceId = sp.getString("device_id", "");
        if (deviceId.isEmpty()) {
            deviceId = "apk-" + UUID.randomUUID().toString().substring(0, 8);
            sp.edit().putString("device_id", deviceId).apply();
        }
        deviceName = sp.getString("device_name", Build.MODEL != null ? Build.MODEL : "Android Phone");
        pcUrl = sp.getString("pc_url", "");
        pcName = sp.getString("pc_name", pcUrl.isEmpty() ? "" : "PC");
        authToken = sp.getString("auth_token", "");
        pausedReceive = sp.getBoolean("paused_receive", false);
        autoOpenLinks = sp.getBoolean("auto_open_links", false);
        detectCopiedLinks = sp.getBoolean("detect_copied_links", true);
        autoCameraSync = sp.getBoolean("auto_camera_sync", false);
        keepBgActive = sp.getBoolean("keep_bg_active", false);
        allowBrowseFiles = sp.getBoolean("allow_browse_files", true);
        allowSmsToPc = sp.getBoolean("allow_sms_to_pc", true);
        allowNotifsToPc = sp.getBoolean("allow_notifs_to_pc", true);
        allowContactsSync = sp.getBoolean("allow_contacts_sync", true);
        audioBufferMode = sp.getInt("audio_buffer_mode", 1);
        phoneAudioVolPct = sp.getInt("phone_audio_vol", 100);
        phoneAudioMuted = sp.getBoolean("phone_audio_muted", false);
        lastSeenChatTs = sp.getLong("last_chat_ts", 0);
        bootEpochSec = System.currentTimeMillis() / 1000L;
        if (autoCameraSync) autoCameraSinceSec = bootEpochSec - 20;

        // Only pin the foreground service when "Keep Active in Background" is enabled
        if (!pcUrl.isEmpty() && keepBgActive) {
            startQuietLinkForeground();
        }
        ioPool.execute(this::runPhoneStorageServer);
        ioPool.execute(this::runPhoneDiscoveryResponder);
        ioPool.execute(this::runPcBeaconListener);
        ioPool.execute(this::runUploadWorker);
        ioPool.execute(this::runSseController);

        if (pcUrl.isEmpty()) {
            ioPool.execute(this::discoverPcUdp);
        } else {
            if (keepBgActive && connected) {
                acquireIdleAndMulticastLocks();
            }
            flushOutboxNow();
        }

        registerBatteryWatcher();
        registerCameraWatcher();
        registerSmsWatcher();
        if (detectCopiedLinks) {
            registerClipboardWatcher();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP_AUDIO.equals(intent.getAction())) {
            stopPcSpeaker();
            return START_STICKY;
        }
        if (intent != null && ACTION_SEND_CLIP_URL.equals(intent.getAction())) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIF_LINK_POPUP_ID);
            } catch (Exception ignored) {}
            String url = intent.getStringExtra("clip_url");
            if (url != null && !url.trim().isEmpty()) {
                sendChatMessage(url.trim());
            }
            return START_STICKY;
        }
        if (intent != null && intent.hasExtra("set_pc_url")) {
            setPcUrl(intent.getStringExtra("set_pc_url"));
        }
        if (!pcUrl.isEmpty() && keepBgActive) {
            startQuietLinkForeground();
        }
        return START_STICKY;
    }

    public static boolean hasActiveTransfers() {
        synchronized (sendList) {
            for (TransferEntry e : sendList) {
                if ("active".equals(e.status) || "queued".equals(e.status)) return true;
            }
        }
        synchronized (recvList) {
            for (TransferEntry e : recvList) {
                if ("active".equals(e.status)) return true;
            }
        }
        return false;
    }

    /** Keep background service alive only when "Keep Active in Background" is ON or a task is actively running. */
    public static boolean shouldKeepAlive() {
        return keepBgActive || autoCameraSync || hasActiveTransfers() || isRinging || pcSpeakerOnPhone
            || shutdownAtMs > System.currentTimeMillis();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (keepBgActive && pcUrl != null && !pcUrl.isEmpty()) {
            try {
                Intent restart = new Intent(getApplicationContext(), DropLaneBootReceiver.class);
                restart.setAction(DropLaneBootReceiver.ACTION_RESTART);
                PendingIntent pi = PendingIntent.getBroadcast(
                    getApplicationContext(),
                    777,
                    restart,
                    PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0)
                );
                android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
                if (am != null) {
                    am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        android.os.SystemClock.elapsedRealtime() + 1500, pi);
                }
            } catch (Exception ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        stopFindMyPhone();
        stopAllWirelessAudio();
        try { if (batteryReceiver != null) unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        try { if (cameraObserver != null) getContentResolver().unregisterContentObserver(cameraObserver); } catch (Exception ignored) {}
        try { if (smsObserver != null) getContentResolver().unregisterContentObserver(smsObserver); } catch (Exception ignored) {}
        unregisterClipboardWatcher();
        releaseIdleAndMulticastLocks();
        releaseAudioLocks();
        releaseTransferLocks();
        wakeSseController();
        try { if (activeSseConn != null) activeSseConn.disconnect(); } catch (Exception ignored) {}
        try { if (phoneServer != null) phoneServer.close(); } catch (Exception ignored) {}
        ioPool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void startQuietLinkForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(CH_ID, "DropLane Connection", NotificationManager.IMPORTANCE_MIN);
                ch.setDescription("Keeps DropLane ready for instant PC notifications");
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Intent oi = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 10, oi,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_ID)
                : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("DropLane")
                .setContentText(connected ? ("Ready • " + pcName) : "Listening for PC")
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_MIN);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(101, b.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(101, b.build());
            }
        } catch (Exception ignored) {}
    }

    private void startAudioForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(CH_AUDIO, "PC Audio Playback", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Intent oi = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 11, oi,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Intent stopI = new Intent(this, DropLaneService.class).setAction(ACTION_STOP_AUDIO);
            PendingIntent stopPi = PendingIntent.getService(this, 12, stopI,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_AUDIO)
                : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("PC Audio Playing")
                .setContentText("Streaming from " + pcName)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
                .setPriority(Notification.PRIORITY_LOW);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(101, b.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(101, b.build());
            }
        } catch (Exception ignored) {}
    }

    private void updateNotif(String text) {
        if (pcSpeakerOnPhone) return;
        if (!pcUrl.isEmpty()) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm == null) return;
                Intent oi = new Intent(this, MainActivity.class);
                PendingIntent pi = PendingIntent.getActivity(this, 10, oi,
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
                Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CH_ID)
                    : new Notification.Builder(this);
                b.setSmallIcon(R.drawable.ic_notif)
                    .setContentTitle("DropLane")
                    .setContentText(text)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setPriority(Notification.PRIORITY_MIN);
                nm.notify(101, b.build());
            } catch (Exception ignored) {}
        }
    }

    public static String extractKeyFromUrl(String raw) {
        if (raw == null) return "";
        int qi = raw.indexOf('?');
        if (qi < 0) return "";
        String q = raw.substring(qi + 1);
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = pair.substring(0, eq).trim();
                if ("key".equals(k) || "token".equals(k)) {
                    try { return URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim(); } catch (Exception ignored) {}
                }
            }
        }
        return "";
    }

    public static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        int qi = s.indexOf('?');
        if (qi >= 0) s = s.substring(0, qi);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        boolean isHttps = s.toLowerCase().startsWith("https://");
        if (!isHttps) {
            // Only append :4747 to plain http:// bare host/IP with no explicit port or path
            int schemeEnd = 7;
            int slash = s.indexOf('/', schemeEnd);
            String hostPart = slash > 0 ? s.substring(schemeEnd, slash) : s.substring(schemeEnd);
            if (!hostPart.isEmpty() && !hostPart.contains(":")) {
                s = "http://" + hostPart + ":4747" + (slash > 0 ? s.substring(slash) : "");
            }
        }
        return s;
    }

    private void applyAuth(HttpURLConnection c) {
        if (deviceId != null && !deviceId.isEmpty()) {
            c.setRequestProperty("x-droplane-device-id", deviceId);
        }
        if (authToken != null && !authToken.isEmpty()) {
            c.setRequestProperty("x-droplane-token", authToken);
            c.setRequestProperty("x-droplane-key", authToken);
        }
    }

    private static void configureTimeouts(HttpURLConnection c, int connectMs, int readMs) {
        if (c == null) return;
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
    }

    public static void recordError(String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        lastError = msg.trim();
        lastErrorTs = System.currentTimeMillis();
    }

    public static void clearError() {
        lastError = "";
        lastErrorTs = 0L;
    }

    private static String describeHttpError(int code) {
        if (code == 401 || code == 403) return "Auth failed (" + code + ")";
        return "HTTP " + code;
    }

    private static String describeException(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) return "Timeout — PC unreachable";
        if (e instanceof java.net.ConnectException
                || e instanceof java.net.NoRouteToHostException
                || e instanceof java.net.UnknownHostException) {
            return "PC unreachable";
        }
        String m = e != null ? e.getMessage() : null;
        return (m != null && !m.isEmpty()) ? m : "Network error";
    }

    private static boolean checkResponseOk(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        if (code >= 200 && code < 300) {
            clearError();
            return true;
        }
        recordError(describeHttpError(code));
        return false;
    }

    public static String testConnection(Context ctx, String targetUrl, String devId, String token) {
        String base = normalizeUrl(targetUrl);
        if (base.isEmpty()) {
            recordError("No PC configured");
            return "No PC configured";
        }
        HttpURLConnection c = null;
        long t0 = System.currentTimeMillis();
        try {
            c = (HttpURLConnection) new URL(base + "/api/info?device_id=" + enc(devId == null ? "" : devId)).openConnection();
            configureTimeouts(c, 4000, 4000);
            if (devId != null && !devId.isEmpty()) c.setRequestProperty("x-droplane-device-id", devId);
            if (token != null && !token.isEmpty()) {
                c.setRequestProperty("x-droplane-token", token);
                c.setRequestProperty("x-droplane-key", token);
            }
            int code = c.getResponseCode();
            long ms = Math.max(1L, System.currentTimeMillis() - t0);
            if (code >= 200 && code < 300) {
                clearError();
                return "Connected (" + ms + " ms)";
            }
            String err = describeHttpError(code);
            recordError(err);
            return err;
        } catch (Exception e) {
            String err = describeException(e);
            recordError(err);
            return err;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    public String testConnectionNow() {
        return testConnection(this, pcUrl, deviceId, authToken);
    }

    public static String categoryKeyForFile(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= filename.length()) return "";
        String ext = filename.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        switch (ext) {
            case "mp4": case "mkv": case "avi": case "mov": case "webm":
            case "wmv": case "flv": case "m4v": case "3gp": case "ts":
            case "srt": case "vtt":
                return "videos";
            case "jpg": case "jpeg": case "png": case "gif": case "webp":
            case "bmp": case "heic": case "heif": case "svg": case "tif":
            case "tiff": case "raw": case "dng":
                return "images";
            case "pdf": case "doc": case "docx": case "xls": case "xlsx":
            case "ppt": case "pptx": case "txt": case "md": case "rtf":
            case "csv": case "odt": case "ods": case "odp": case "epub":
            case "json": case "xml":
                return "documents";
            case "mp3": case "wav": case "flac": case "aac": case "ogg":
            case "m4a": case "wma": case "opus": case "amr": case "mid":
            case "midi":
                return "audio";
            default:
                return "";
        }
    }

    public File resolveIncomingDir(String filename) {
        File def = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
        String cat = categoryKeyForFile(filename);
        if (!cat.isEmpty()) {
            String custom = getSharedPreferences("droplane", MODE_PRIVATE).getString("save_dir_" + cat, "");
            if (custom != null && !custom.trim().isEmpty()) {
                File f = new File(custom.trim());
                if (f.exists() || f.mkdirs()) return f;
            }
        }
        if (!def.exists()) def.mkdirs();
        return def;
    }

    public String getCategoryRelPath(File destDir) {
        try {
            File extRoot = Environment.getExternalStorageDirectory();
            String rootPath = extRoot.getCanonicalPath();
            String destPath = destDir.getCanonicalPath();
            if (destPath.startsWith(rootPath + File.separator)) {
                return destPath.substring(rootPath.length() + 1).replace('\\', '/');
            }
        } catch (Exception ignored) {}
        return Environment.DIRECTORY_DOWNLOADS + "/DropLane";
    }

    private static String csvEscape(String s) {
        if (s == null) return "";
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static List<String> parseCsvRow(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static String normalizeImportPhone(String raw) {
        if (raw == null) return "";
        String p = raw.trim();
        if (p.startsWith("=\"")) p = p.substring(2);
        while (p.startsWith("'") || p.startsWith("\"")) p = p.substring(1);
        while (p.endsWith("\"")) p = p.substring(0, p.length() - 1);
        p = p.trim();
        if (p.isEmpty()) return "";
        String digits = p.replaceAll("[\\s\\-\\(\\)]", "");
        if (digits.startsWith("+")) return digits;
        if (digits.matches("1\\d{9}")) return "0" + digits;
        return digits;
    }

    private byte[] exportContactsCsvBytes() {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("id,name,phone,type,storage\r\n");
        ContentResolver cr = getContentResolver();
        String[] proj = {
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
            ContactsContract.RawContacts.ACCOUNT_TYPE,
            ContactsContract.RawContacts.ACCOUNT_NAME
        };
        try (Cursor c = cr.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (c != null) {
                Set<String> seenPhones = new HashSet<>();
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String name = c.getString(1);
                    String num = c.getString(2);
                    int typeInt = c.getInt(3);
                    String label = c.getString(4);
                    String accType = c.getString(5);
                    String accName = c.getString(6);

                    String accLow = ((accType == null ? "" : accType) + " " + (accName == null ? "" : accName))
                        .toLowerCase(java.util.Locale.ROOT);
                    if (accLow.contains("whatsapp business")
                            || accLow.contains("whatsapp")
                            || accLow.contains("telegram")
                            || accLow.contains("messenger")
                            || accLow.contains("meet")) {
                        continue;
                    }

                    String normPhone = normalizeImportPhone(num);
                    if (normPhone.isEmpty() || !seenPhones.add(normPhone)) {
                        continue;
                    }

                    String typeStr = String.valueOf(ContactsContract.CommonDataKinds.Phone.getTypeLabel(getResources(), typeInt, label));
                    String storage;
                    if (accType != null && accType.toLowerCase(java.util.Locale.ROOT).contains("sim")) {
                        storage = "SIM";
                    } else if (accName != null && !accName.trim().isEmpty()) {
                        storage = accName.trim();
                    } else if (accType != null && !accType.trim().isEmpty()) {
                        storage = accType.trim();
                    } else {
                        storage = "Phone";
                    }
                    String trimmedNum = num == null ? "" : num.trim();
                    String safeNum = trimmedNum.replace("\"", "\"\"");
                    String excelPhone = "=\"" + safeNum + "\"";
                    sb.append(csvEscape(id == null ? "" : id)).append(',')
                      .append(csvEscape(name == null ? "" : name)).append(',')
                      .append(csvEscape(excelPhone)).append(',')
                      .append(csvEscape(typeStr)).append(',')
                      .append(csvEscape(storage)).append("\r\n");
                }
            }
        } catch (Exception ignored) {}
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private JSONObject importContactsCsv(String csv) {
        JSONObject res = new JSONObject();
        int imported = 0, updated = 0, skipped = 0;
        if (csv == null) csv = "";
        if (csv.startsWith("\uFEFF")) csv = csv.substring(1);

        ContentResolver cr = getContentResolver();
        Set<String> existingPhones = new HashSet<>();
        Map<String, Long> contactIdToRawId = new HashMap<>();
        try (Cursor c = cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String cid = c.getString(0);
                    long rawId = c.getLong(1);
                    String np = normalizeImportPhone(c.getString(2));
                    if (cid != null && !cid.isEmpty() && !contactIdToRawId.containsKey(cid)) {
                        contactIdToRawId.put(cid, rawId);
                    }
                    if (!np.isEmpty()) existingPhones.add(np);
                }
            }
        } catch (Exception ignored) {}

        String[] lines = csv.split("\\r?\\n");
        boolean headerSkipped = false;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            List<String> cols = parseCsvRow(rawLine);
            if (!headerSkipped) {
                headerSkipped = true;
                String c0 = cols.size() > 0 ? cols.get(0).trim().toLowerCase(java.util.Locale.ROOT) : "";
                String c1 = cols.size() > 1 ? cols.get(1).trim().toLowerCase(java.util.Locale.ROOT) : "";
                if ("id".equals(c0) || "name".equals(c1)) continue;
            }
            String id = cols.size() > 0 ? cols.get(0).trim() : "";
            String name = cols.size() > 1 ? cols.get(1).trim() : "";
            String rawPhone = cols.size() > 2 ? cols.get(2) : "";
            String phone = normalizeImportPhone(rawPhone);
            if (phone.isEmpty()) {
                skipped++;
                continue;
            }
            if (existingPhones.contains(phone)) {
                skipped++;
                continue;
            }
            try {
                if (!id.isEmpty() && contactIdToRawId.containsKey(id)) {
                    long rawId = contactIdToRawId.get(id);
                    ArrayList<ContentProviderOperation> ops = new ArrayList<>();
                    ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawId)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build());
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                    existingPhones.add(phone);
                    updated++;
                } else {
                    ArrayList<ContentProviderOperation> ops = new ArrayList<>();
                    ops.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                        .build());
                    if (!name.isEmpty()) {
                        ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                            .build());
                    }
                    ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build());
                    cr.applyBatch(ContactsContract.AUTHORITY, ops);
                    existingPhones.add(phone);
                    imported++;
                }
            } catch (Exception ignored) {
                skipped++;
            }
        }
        try {
            res.put("ok", true);
            res.put("imported", imported);
            res.put("updated", updated);
            res.put("skipped", skipped);
        } catch (Exception ignored) {}
        return res;
    }

    public void setPcUrl(String rawUrl) {
        String key = extractKeyFromUrl(rawUrl);
        String clean = normalizeUrl(rawUrl);
        if (clean.isEmpty()) return;
        SharedPreferences.Editor ed = getSharedPreferences("droplane", MODE_PRIVATE).edit();
        if (!key.isEmpty()) {
            authToken = key;
            ed.putString("auth_token", key);
        }
        pcUrl = clean;
        ed.putString("pc_url", clean).apply();
        if (keepBgActive) {
            startQuietLinkForeground();
        }
        try { if (activeSseConn != null) activeSseConn.disconnect(); } catch (Exception ignored) {}
        wakeSseController();
        broadcastState(true);
    }

    public void setKeepBgActive(boolean enable) {
        keepBgActive = enable;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("keep_bg_active", enable).apply();
        if (enable) {
            if (connected) {
                startQuietLinkForeground();
                acquireIdleAndMulticastLocks();
            }
        } else {
            releaseIdleAndMulticastLocks();
            if (!hasActiveTransfers() && !pcSpeakerOnPhone && !isRinging) {
                releaseTransferLocks();
                try {
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
                    else stopForeground(true);
                } catch (Exception ignored) {}
            }
        }
        broadcastState(true);
    }

    public void setAllowBrowseFiles(boolean allow) {
        allowBrowseFiles = allow;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("allow_browse_files", allow).apply();
        broadcastState(true);
    }

    public void setAllowSmsToPc(boolean allow) {
        allowSmsToPc = allow;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("allow_sms_to_pc", allow).apply();
        broadcastState(true);
    }

    public void setAllowNotifsToPc(boolean allow) {
        allowNotifsToPc = allow;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("allow_notifs_to_pc", allow).apply();
        broadcastState(true);
    }

    public void setAllowContactsSync(boolean allow) {
        allowContactsSync = allow;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("allow_contacts_sync", allow).apply();
        broadcastState(true);
    }

    public void setDeviceName(String name) {
        if (name == null || name.trim().isEmpty()) return;
        deviceName = name.trim();
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putString("device_name", deviceName).apply();
        try { if (activeSseConn != null) activeSseConn.disconnect(); } catch (Exception ignored) {}
        broadcastState(true);
    }

    public void setPausedReceive(boolean paused) {
        pausedReceive = paused;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("paused_receive", paused).apply();
        updateNotif(paused ? "Receiving Paused" : (connected ? "Connected • " + pcName : "DropLane Ready"));
        broadcastState(true);
    }

    public void setAutoOpenLinks(boolean auto) {
        autoOpenLinks = auto;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("auto_open_links", auto).apply();
        broadcastState(true);
    }

    public void setDetectCopiedLinks(boolean enable) {
        detectCopiedLinks = enable;
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("detect_copied_links", enable).apply();
        if (enable) registerClipboardWatcher();
        else unregisterClipboardWatcher();
        broadcastState(true);
    }

    public void markChatRead() {
        long maxTs = lastSeenChatTs;
        synchronized (chatList) {
            for (ChatEntry c : chatList) {
                if (c.ts > maxTs) maxTs = c.ts;
            }
        }
        if (maxTs > lastSeenChatTs) {
            lastSeenChatTs = maxTs;
            getSharedPreferences("droplane", MODE_PRIVATE).edit().putLong("last_chat_ts", lastSeenChatTs).apply();
            broadcastState(true);
        }
    }

    public boolean hasUnreadChat() {
        synchronized (chatList) {
            for (ChatEntry c : chatList) {
                if (!"mobile".equals(c.senderType) && c.ts > lastSeenChatTs) return true;
            }
        }
        return false;
    }

    public void triggerFindMyPhone(String from) {
        stopFindMyPhone();
        isRinging = true;
        broadcastState(true);
        sendToast("Find My Phone: " + from);
        ioPool.execute(this::sendCurrentLocationToPc);
        ioPool.execute(() -> {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    prevAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
                    am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
                }
                Uri alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (alarmUri == null) alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (alarmUri == null) alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                MediaPlayer mp = new MediaPlayer();
                mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
                mp.setDataSource(getApplicationContext(), alarmUri);
                mp.setLooping(true);
                mp.prepare();
                mp.start();
                ringPlayer = mp;

                Vibrator vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (vib != null && vib.hasVibrator()) {
                    long[] pattern = {0, 500, 250, 500};
                    if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(pattern, 0));
                    else vib.vibrate(pattern, 0);
                }
            } catch (Exception ignored) {
                isRinging = false;
                broadcastState(true);
            }
        });
    }

    public void stopFindMyPhone() {
        isRinging = false;
        try {
            if (ringPlayer != null) {
                if (ringPlayer.isPlaying()) ringPlayer.stop();
                ringPlayer.release();
                ringPlayer = null;
            }
        } catch (Exception ignored) {}
        try {
            if (prevAlarmVolume >= 0) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, prevAlarmVolume, 0);
                prevAlarmVolume = -1;
            }
        } catch (Exception ignored) {}
        try {
            Vibrator vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vib != null) vib.cancel();
        } catch (Exception ignored) {}
        broadcastState(true);
    }

    private void sendCurrentLocationToPc() {
        if (pcUrl == null || pcUrl.isEmpty()) return;
        try {
            boolean fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean coarse = checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            if (!fine && !coarse) {
                sendToast("Allow Location permission in DropLane for GPS");
                return;
            }
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return;
            boolean gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            if (!gpsEnabled) {
                sendToast("GPS is OFF — turn on Location for exact GPS");
                try {
                    Intent locIntent = new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                    locIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(locIntent);
                } catch (Exception ignored) {}
            }
            Location best = null;
            for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(prov);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (Exception ignored) {}
            }
            if (best != null) {
                postLocationJson(best.getLatitude(), best.getLongitude(), best.getAccuracy(), gpsEnabled);
            }
            bgHandler.post(() -> {
                try {
                    String activeProv = gpsEnabled ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
                    lm.requestSingleUpdate(activeProv, new LocationListener() {
                        @Override public void onLocationChanged(Location loc) {
                            if (loc != null) ioPool.execute(() -> postLocationJson(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), gpsEnabled));
                        }
                        @Override public void onStatusChanged(String p, int s, Bundle b) {}
                        @Override public void onProviderEnabled(String p) {}
                        @Override public void onProviderDisabled(String p) {}
                    }, Looper.getMainLooper());
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void postLocationJson(double lat, double lon, float acc, boolean gpsEnabled) {
        if (pcUrl == null || pcUrl.isEmpty()) return;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(pcUrl + "/api/phone/location").openConnection();
            configureTimeouts(c, 5000, 10000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            applyAuth(c);
            JSONObject b = new JSONObject();
            b.put("device_id", deviceId);
            b.put("device_name", deviceName);
            b.put("lat", lat);
            b.put("lon", lon);
            b.put("accuracy", acc);
            b.put("gps_enabled", gpsEnabled);
            try (OutputStream os = c.getOutputStream()) {
                os.write(b.toString().getBytes(StandardCharsets.UTF_8));
            }
            checkResponseOk(c);
        } catch (Exception e) {
            recordError(describeException(e));
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
        }
    }

    private void runPhoneDiscoveryResponder() {
        try (DatagramSocket sock = new DatagramSocket(UDP_PHONE_LISTEN_PORT)) {
            sock.setBroadcast(true);
            byte[] buf = new byte[512];
            while (running) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                sock.receive(pkt);
                String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                if (msg.contains("DROPLANE_SCAN_PHONE")) {
                    JSONObject reply = new JSONObject();
                    reply.put("app", "DropLanePhone");
                    reply.put("id", deviceId);
                    reply.put("name", deviceName);
                    reply.put("phone_port", PHONE_SERVER_PORT);
                    byte[] rb = reply.toString().getBytes(StandardCharsets.UTF_8);
                    sock.send(new DatagramPacket(rb, rb.length, pkt.getAddress(), pkt.getPort()));
                    if (pcUrl == null || pcUrl.isEmpty()) {
                        setPcUrl("http://" + pkt.getAddress().getHostAddress() + ":4747");
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private void recordFoundPc(String pcId, String name, String ip, int port) {
        String key = (pcId != null && !pcId.isEmpty()) ? pcId : ip;
        String url = "http://" + ip + ":" + port;
        boolean isNew = !foundPcs.containsKey(key);
        FoundPc fp = new FoundPc();
        fp.pcId = key;
        fp.name = (name != null && !name.isEmpty()) ? name : "PC";
        fp.url = url;
        fp.lastSeenMs = System.currentTimeMillis();
        foundPcs.put(key, fp);
        if (pcUrl == null || pcUrl.isEmpty()) {
            pcName = fp.name;
            setPcUrl(url);
            sendToast("Found PC: " + fp.name);
        } else if (isNew) {
            broadcastState(true);
        }
    }

    private void runPcBeaconListener() {
        try (DatagramSocket sock = new DatagramSocket(UDP_BEACON_LISTEN_PORT)) {
            sock.setBroadcast(true);
            byte[] buf = new byte[1024];
            while (running) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                sock.receive(pkt);
                String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                try {
                    JSONObject obj = new JSONObject(msg);
                    if ("DropLane".equals(obj.optString("app"))) {
                        recordFoundPc(
                            obj.optString("pc_id", ""),
                            obj.optString("name", "PC"),
                            pkt.getAddress().getHostAddress(),
                            obj.optInt("port", 4747)
                        );
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    public void discoverPcUdp() {
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setBroadcast(true);
            sock.setSoTimeout(450);
            byte[] req = "DROPLANE_DISCOVER".getBytes(StandardCharsets.UTF_8);
            byte[] buf = new byte[1024];
            boolean foundAny = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                try { sock.send(new DatagramPacket(req, req.length, InetAddress.getByName("255.255.255.255"), UDP_DISCOVER_PORT)); } catch (Exception ignored) {}
                try {
                    for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                        if (ni.isLoopback() || !ni.isUp()) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            InetAddress bc = ia.getBroadcast();
                            if (bc != null) sock.send(new DatagramPacket(req, req.length, bc, UDP_DISCOVER_PORT));
                        }
                    }
                } catch (Exception ignored) {}
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(msg);
                    if ("DropLane".equals(obj.optString("app"))) {
                        int port = obj.optInt("port", 4747);
                        String name = obj.optString("name", "PC");
                        String pcId = obj.optString("pc_id", "");
                        String foundUrl = "http://" + pkt.getAddress().getHostAddress() + ":" + port;
                        recordFoundPc(pcId, name, pkt.getAddress().getHostAddress(), port);
                        pcName = name;
                        setPcUrl(foundUrl);
                        sendToast("Found PC: " + name);
                        foundAny = true;
                        break;
                    }
                } catch (Exception ignored) {}
            }
            if (!foundAny && !foundPcs.isEmpty()) {
                for (FoundPc fp : foundPcs.values()) {
                    if (System.currentTimeMillis() - fp.lastSeenMs < 15000) {
                        pcName = fp.name;
                        setPcUrl(fp.url);
                        sendToast("Connected to " + fp.name);
                        foundAny = true;
                        break;
                    }
                }
            }
            if (!foundAny) broadcastState(true);
        } catch (Exception ignored) {
            broadcastState(true);
        }
    }

    private final Object sseSleepMonitor = new Object();
    private volatile boolean sseWakeReset = false;

    private void wakeSseController() {
        sseWakeReset = true;
        synchronized (sseSleepMonitor) {
            sseSleepMonitor.notifyAll();
        }
    }

    private void sleepSseBackoff(long waitMs) throws InterruptedException {
        synchronized (sseSleepMonitor) {
            if (running && !sseWakeReset) {
                sseSleepMonitor.wait(waitMs);
            }
        }
    }

    private void runSseController() {
        final long[] backoffSteps = {2000L, 5000L, 15000L};
        int backoffIdx = 0;
        while (running) {
            if (sseWakeReset) {
                sseWakeReset = false;
                backoffIdx = 0;
            }
            String base = pcUrl;
            if (base == null || base.isEmpty()) {
                releaseIdleAndMulticastLocks();
                long waitMs = backoffSteps[backoffIdx];
                if (backoffIdx < backoffSteps.length - 1) backoffIdx++;
                try { sleepSseBackoff(waitMs); } catch (InterruptedException e) { break; }
                continue;
            }
            try {
                fetchInitialInfo(base);
                String sseUrl = base + "/api/events?device_id=" + enc(deviceId)
                    + "&name=" + enc(deviceName)
                    + "&type=mobile&phone_port=" + PHONE_SERVER_PORT
                    + (authToken.isEmpty() ? "" : "&key=" + enc(authToken) + "&token=" + enc(authToken));
                HttpURLConnection conn = (HttpURLConnection) new URL(sseUrl).openConnection();
                configureTimeouts(conn, 6000, 45000);
                conn.setRequestProperty("Accept", "text/event-stream");
                applyAuth(conn);
                activeSseConn = conn;

                int sseCode = conn.getResponseCode();
                if (sseCode == 200) {
                    clearError();
                    backoffIdx = 0;
                    waitingApproval = false;
                    connected = true;
                    if (keepBgActive) {
                        startQuietLinkForeground();
                        acquireIdleAndMulticastLocks();
                    }
                    if (pcName == null || pcName.trim().isEmpty() || "Searching PC...".equals(pcName)) {
                        String fallbackName = "PC";
                        try {
                            String host = new URL(base).getHost();
                            if (host != null && !host.isEmpty()) fallbackName = host;
                        } catch (Exception ignored) {}
                        pcName = fallbackName;
                        ioPool.execute(() -> fetchInitialInfo(base));
                    }
                    updateNotif("Connected • " + pcName);
                    broadcastState(true);
                    reportBatteryNow(true);
                    flushOutboxNow();
                    BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while (running && (line = br.readLine()) != null) {
                        if (line.startsWith("data: ")) {
                            handleSseEvent(line.substring(6).trim());
                        }
                    }
                } else if (sseCode == 403) {
                    recordError(describeHttpError(sseCode));
                    waitingApproval = true;
                    connected = false;
                    releaseIdleAndMulticastLocks();
                    updateNotif("Waiting for PC approval...");
                    broadcastState(true);
                } else {
                    recordError(describeHttpError(sseCode));
                }
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (activeSseConn != null) {
                    try { activeSseConn.disconnect(); } catch (Exception ignored) {}
                    activeSseConn = null;
                }
            }
            connected = false;
            releaseIdleAndMulticastLocks();
            updateNotif(waitingApproval ? "Waiting for PC approval..." : (pcUrl.isEmpty() ? "Ready to link PC" : "Reconnecting..."));
            broadcastState(true);
            long waitMs = backoffSteps[backoffIdx];
            if (backoffIdx < backoffSteps.length - 1) backoffIdx++;
            try { sleepSseBackoff(waitMs); } catch (InterruptedException e) { break; }
        }
    }

    private void fetchInitialInfo(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/info?device_id=" + enc(deviceId)).openConnection();
            configureTimeouts(c, 5000, 10000);
            applyAuth(c);
            int code = c.getResponseCode();
            if (code == 200) {
                clearError();
                JSONObject info = new JSONObject(readAllText(c.getInputStream()));
                String fetchedName = info.optString("device_name", "").trim();
                if (!fetchedName.isEmpty() && !"Searching PC...".equals(fetchedName)) {
                    pcName = fetchedName;
                    getSharedPreferences("droplane", MODE_PRIVATE).edit().putString("pc_name", pcName).apply();
                } else if (pcName == null || pcName.trim().isEmpty() || "Searching PC...".equals(pcName)) {
                    pcName = "PC";
                }
                waitingApproval = !info.optBoolean("approved", true);
                shutdownAtMs = info.optLong("shutdown_at_ms", 0L);
                pcKeepAwake = info.optBoolean("keep_awake", false);
                JSONObject volObj = info.optJSONObject("pc_volume");
                if (volObj != null) {
                    pcVolumePct = volObj.optInt("level", pcVolumePct);
                    pcVolumeMuted = volObj.optBoolean("muted", false);
                }
                pcSaveDir = info.optString("save_dir", pcSaveDir == null ? "" : pcSaveDir);
                JSONArray rulesArr = info.optJSONArray("folder_rules");
                if (rulesArr != null) folderRules = rulesArr;
                if (info.has("auto_camera_sync")) {
                    autoCameraSync = info.optBoolean("auto_camera_sync", false);
                    getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("auto_camera_sync", autoCameraSync).apply();
                }
                JSONArray clip = info.optJSONArray("clipboard");
                if (clip != null) updateChatFromJson(clip, false);
                flushOutboxNow();
                ioPool.execute(this::syncAllSmsMessages);
                JSONArray offs = info.optJSONArray("offers");
                if (offs != null) {
                    for (int i = 0; i < offs.length(); i++) {
                        JSONObject off = offs.getJSONObject(i);
                        ioPool.execute(() -> downloadOfferDirect(off));
                    }
                }
                broadcastState(true);
            } else {
                recordError(describeHttpError(code));
            }
        } catch (Exception e) {
            recordError(describeException(e));
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
        }
    }

    public void refreshInfoNow() {
        if (pcUrl != null && !pcUrl.isEmpty()) {
            ioPool.execute(() -> fetchInitialInfo(pcUrl));
        }
    }

    private void handleSseEvent(String jsonStr) {
        try {
            JSONObject ev = new JSONObject(jsonStr);
            String type = ev.optString("event");
            JSONObject data = ev.optJSONObject("data");
            if (data == null) return;
            if ("offer_created".equals(type)) {
                JSONObject off = data.optJSONObject("offer");
                if (off != null) ioPool.execute(() -> downloadOfferDirect(off));
            } else if ("clipboard_updated".equals(type)) {
                JSONArray arr = data.optJSONArray("items");
                if (arr != null) updateChatFromJson(arr, true);
                broadcastState(true);
            } else if ("ping".equals(type)) {
                String tgt = data.optString("target_device_id", "");
                if (tgt.isEmpty() || tgt.equals(deviceId)) {
                    triggerFindMyPhone(data.optString("from", "PC"));
                }
            } else if ("power_updated".equals(type)) {
                shutdownAtMs = data.optLong("shutdown_at_ms", 0L);
                broadcastState(true);
            } else if ("settings_updated".equals(type)) {
                boolean changed = false;
                String forDev = data.optString("device_id", "");
                if (data.has("auto_camera_sync") && (forDev.isEmpty() || forDev.equals(deviceId))) {
                    autoCameraSync = data.optBoolean("auto_camera_sync", false);
                    if (autoCameraSync) {
                        autoCameraSinceSec = System.currentTimeMillis() / 1000L - 15;
                        syncedPhotoIds.clear();
                    }
                    getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("auto_camera_sync", autoCameraSync).apply();
                    changed = true;
                }
                if (data.has("save_dir")) {
                    pcSaveDir = data.optString("save_dir", "");
                    changed = true;
                }
                if (data.has("folder_rules")) {
                    JSONArray ra = data.optJSONArray("folder_rules");
                    if (ra != null) { folderRules = ra; changed = true; }
                }
                if (changed) broadcastState(true);
            } else if ("audio_stopped_by_pc".equals(type)) {
                if (pcSpeakerOnPhone) stopPcSpeaker();
            } else if ("sync_sms".equals(type)) {
                ioPool.execute(this::syncAllSmsMessages);
            }
        } catch (Exception ignored) {}
    }

    private void updateChatFromJson(JSONArray arr, boolean checkAutoOpen) {
        List<ChatEntry> next = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            ChatEntry ce = new ChatEntry();
            ce.id = o.optString("id");
            ce.text = o.optString("text");
            ce.senderName = o.optString("sender_name", "Peer");
            ce.senderType = o.optString("sender_type", "pc");
            ce.ts = o.optLong("ts", 0);
            ce.kind = o.optString("kind", "text");
            ce.mediaUrl = o.optString("media_url", "");
            ce.mediaName = o.optString("media_name", "");
            ce.pinned = o.optBoolean("pinned", false);
            next.add(ce);
        }
        String prevTopId = null;
        JSONArray ackIds = new JSONArray();
        synchronized (chatList) {
            if (!chatList.isEmpty()) prevTopId = chatList.get(0).id;
            chatList.clear();
            chatList.addAll(next);
        }
        for (ChatEntry ce : next) {
            if (ce.text != null && !ce.text.trim().isEmpty()) {
                recordOwnClipText(ce.text);
            }
            if (!"mobile".equals(ce.senderType) && ce.id != null && !ce.id.isEmpty()) {
                ackIds.put(ce.id);
            }
        }
        if (ackIds.length() > 0 && pcUrl != null && !pcUrl.isEmpty()) {
            ackClipboardDelivered(ackIds);
        }
        if (checkAutoOpen && !next.isEmpty()) {
            ChatEntry top = next.get(0);
            boolean isNewMsg = top.id != null && !top.id.equals(prevTopId);
            if (isNewMsg && !"mobile".equals(top.senderType)) {
                String body = "text".equals(top.kind) ? (top.text != null ? top.text : "") : (top.mediaName != null && !top.mediaName.isEmpty() ? "Sent: " + top.mediaName : "Sent an attachment");
                showIncomingPopupNotif("msg_" + top.id, (top.senderName != null && !top.senderName.isEmpty()) ? top.senderName : pcName, body, "chat");
            }
            if (autoOpenLinks && !"mobile".equals(top.senderType) && "text".equals(top.kind)
                && (top.text.startsWith("http://") || top.text.startsWith("https://"))) {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(top.text.trim()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception ignored) {}
            }
        }
    }

    private synchronized void downloadOfferDirect(JSONObject off) {
        String offId = off.optString("id");
        if (offId.isEmpty() || downloadedOfferIds.contains(offId)) return;
        String targetDev = off.optString("target_device_id", "");
        if (!targetDev.isEmpty() && deviceId != null && !deviceId.isEmpty() && !targetDev.equals(deviceId)) {
            return;
        }
        if (pausedReceive) {
            HttpURLConnection rc = null;
            try {
                rc = (HttpURLConnection) new URL(pcUrl + "/api/offer/reject").openConnection();
                configureTimeouts(rc, 5000, 10000);
                rc.setRequestMethod("POST");
                rc.setDoOutput(true);
                applyAuth(rc);
                rc.setRequestProperty("Content-Type", "application/json");
                JSONObject b = new JSONObject();
                b.put("offer_id", offId);
                b.put("device_name", deviceName);
                b.put("reason", "Permission not granted");
                try (OutputStream os = rc.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                checkResponseOk(rc);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (rc != null) { try { rc.disconnect(); } catch (Exception ignored) {} }
            }
            sendToast("Blocked transfer (Receiving paused)");
            return;
        }
        JSONArray items = off.optJSONArray("items");
        if (items == null || items.length() == 0) return;

        File dlRoot = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
        if (!dlRoot.exists()) dlRoot.mkdirs();

        boolean allOk = true;
        acquireTransferLocks();
        try {
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            String itemId = it.optString("id");
            String name = it.optString("name", "file.bin");
            boolean isDir = it.optBoolean("is_dir", false);
            long size = it.optLong("size", 0);
            String saveName = isDir ? name + ".zip" : name;

            TransferEntry row = new TransferEntry();
            row.id = offId + "_" + itemId;
            row.name = saveName;
            row.size = size;
            row.status = "active";
            synchronized (recvList) { recvList.add(0, row); }
            broadcastState(true);

            try {
                String urlStr = pcUrl + "/api/offer/" + enc(offId) + "/item/" + enc(itemId)
                    + (authToken.isEmpty() ? "" : "?token=" + enc(authToken));
                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(30000);
                applyAuth(conn);

                long contentLen = conn.getContentLengthLong();
                if (contentLen > 0) row.size = contentLen;
                // Resolve filename extension from Content-Disposition / Content-Type if missing or .bin
                saveName = resolveIncomingFilename(saveName, conn.getHeaderField("Content-Disposition"), conn.getContentType());
                row.name = saveName;

                long t0 = System.currentTimeMillis();
                long loaded = 0;
                byte[] buf = new byte[256 * 1024];
                File targetDir = resolveIncomingDir(saveName);
                File dest = uniqueFile(targetDir, saveName);
                String savedDisplay = dest.getName();
                String savedPath = dest.getAbsolutePath();
                boolean savedOk = false;

                try (InputStream is = conn.getInputStream()) {
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                            loaded += n;
                            row.loaded = loaded;
                            long dt = Math.max(50, System.currentTimeMillis() - t0);
                            row.speedBps = (loaded * 1000L) / dt;
                            broadcastState(false);
                        }
                        savedOk = true;
                        MediaScannerConnection.scanFile(this, new String[]{dest.getAbsolutePath()}, null, null);
                    } catch (Exception ioEx) {
                        // Scoped-storage fallback for Android 10+
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            android.content.ContentValues cv = new android.content.ContentValues();
                            cv.put(MediaStore.Downloads.DISPLAY_NAME, saveName);
                            String msMime = conn.getContentType();
                            if (msMime != null && msMime.contains(";")) msMime = msMime.split(";")[0].trim();
                            if (msMime == null || msMime.isEmpty() || "application/octet-stream".equalsIgnoreCase(msMime)) {
                                int dot = saveName.lastIndexOf('.');
                                if (dot >= 0 && dot + 1 < saveName.length()) {
                                    String gm = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(saveName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
                                    if (gm != null) msMime = gm;
                                }
                            }
                            if (msMime != null && !msMime.isEmpty()) cv.put(MediaStore.Downloads.MIME_TYPE, msMime);
                            cv.put(MediaStore.Downloads.RELATIVE_PATH, getCategoryRelPath(targetDir));
                            cv.put(MediaStore.Downloads.IS_PENDING, 1);
                            Uri msUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                            if (msUri != null) {
                                try (OutputStream mos = getContentResolver().openOutputStream(msUri)) {
                                    if (mos != null) {
                                        int n;
                                        while ((n = is.read(buf)) > 0) {
                                            mos.write(buf, 0, n);
                                            loaded += n;
                                            row.loaded = loaded;
                                            long dt = Math.max(50, System.currentTimeMillis() - t0);
                                            row.speedBps = (loaded * 1000L) / dt;
                                            broadcastState(false);
                                        }
                                    }
                                }
                                cv.clear();
                                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                                getContentResolver().update(msUri, cv, null, null);
                                savedPath = msUri.toString();
                                savedOk = true;
                            }
                        }
                        if (!savedOk) throw ioEx;
                    }
                }
                row.status = "done";
                row.loaded = row.size > 0 ? row.size : loaded;
                row.localPath = savedPath;
                synchronized (recentReceived) {
                    recentReceived.add(0, row);
                    if (recentReceived.size() > 15) recentReceived.remove(recentReceived.size() - 1);
                }
                showIncomingPopupNotif("file_" + offId + "_" + itemId, "Received from " + pcName, savedDisplay, "receive", savedPath);
                sendToast("Saved: " + savedDisplay);
            } catch (Exception e) {
                row.status = "error";
                allOk = false;
            }
            broadcastState(true);
        }
        } finally {
            releaseTransferLocks();
        }

        if (allOk) {
            downloadedOfferIds.add(offId);
            HttpURLConnection dc = null;
            try {
                dc = (HttpURLConnection) new URL(pcUrl + "/api/offers/" + enc(offId)).openConnection();
                configureTimeouts(dc, 5000, 10000);
                dc.setRequestMethod("DELETE");
                applyAuth(dc);
                checkResponseOk(dc);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (dc != null) { try { dc.disconnect(); } catch (Exception ignored) {} }
            }
        }
    }

    public void enqueueUris(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        for (Uri u : uris) uploadQueue.offer(new UploadJob(u, false));
    }

    private void runUploadWorker() {
        while (running) {
            try {
                UploadJob job = uploadQueue.take();
                acquireTransferLocks();
                try {
                    streamUploadUri(job.uri, null, null, job.autoPhoto, false);
                } finally {
                    releaseTransferLocks();
                }
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private boolean hasRealExtension(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= name.length()) return false;
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        return !"bin".equals(ext);
    }

    private String resolveDisplayName(ContentResolver cr, Uri uri, String fallbackStem) {
        String name = null;
        String mime = null;
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (ni >= 0) {
                    String s = c.getString(ni);
                    if (s != null && !s.trim().isEmpty()) name = s.trim();
                }
            }
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) {
            String seg = uri.getLastPathSegment();
            if (seg != null && !seg.trim().isEmpty()) {
                String cleanSeg = seg.trim();
                int colon = cleanSeg.lastIndexOf(':');
                if (colon >= 0 && colon + 1 < cleanSeg.length()) cleanSeg = cleanSeg.substring(colon + 1);
                int slash = cleanSeg.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < cleanSeg.length()) cleanSeg = cleanSeg.substring(slash + 1);
                name = cleanSeg;
            }
        }
        if (name == null || name.isEmpty()) {
            name = fallbackStem != null && !fallbackStem.isEmpty() ? fallbackStem : ("file_" + System.currentTimeMillis());
        }
        try {
            mime = cr.getType(uri);
        } catch (Exception ignored) {}
        if (!hasRealExtension(name) && mime != null && !mime.isEmpty() && !"application/octet-stream".equalsIgnoreCase(mime)) {
            String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.toLowerCase(java.util.Locale.ROOT));
            if (ext != null && !ext.isEmpty()) {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (lower.endsWith(".bin") && name.length() > 4) {
                    name = name.substring(0, name.length() - 4) + "." + ext;
                } else if (!name.contains(".")) {
                    name = name + "." + ext;
                }
            }
        }
        return name;
    }

    private String resolveIncomingFilename(String currentName, String contentDisp, String contentType) {
        String name = (currentName != null && !currentName.trim().isEmpty()) ? currentName.trim() : "";
        if (!hasRealExtension(name) && contentDisp != null) {
            try {
                String fn = null;
                int starIdx = contentDisp.toLowerCase(java.util.Locale.ROOT).indexOf("filename*=utf-8''");
                if (starIdx >= 0) {
                    String rest = contentDisp.substring(starIdx + 17);
                    int semi = rest.indexOf(';');
                    if (semi >= 0) rest = rest.substring(0, semi);
                    fn = java.net.URLDecoder.decode(rest.trim(), "UTF-8");
                } else {
                    int fnIdx = contentDisp.toLowerCase(java.util.Locale.ROOT).indexOf("filename=");
                    if (fnIdx >= 0) {
                        String rest = contentDisp.substring(fnIdx + 9).trim();
                        if (rest.startsWith("\"")) {
                            int endQ = rest.indexOf('"', 1);
                            if (endQ > 1) fn = rest.substring(1, endQ);
                        } else {
                            int semi = rest.indexOf(';');
                            fn = (semi >= 0 ? rest.substring(0, semi) : rest).trim();
                        }
                    }
                }
                if (fn != null && !fn.trim().isEmpty() && (name.isEmpty() || hasRealExtension(fn))) {
                    name = fn.trim();
                }
            } catch (Exception ignored) {}
        }
        if (name.isEmpty()) name = "file_" + System.currentTimeMillis();
        if (!hasRealExtension(name) && contentType != null) {
            String base = contentType.split(";")[0].trim().toLowerCase(java.util.Locale.ROOT);
            if (!base.isEmpty() && !"application/octet-stream".equals(base)) {
                String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(base);
                if (ext != null && !ext.isEmpty()) {
                    if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".bin") && name.length() > 4) {
                        name = name.substring(0, name.length() - 4) + "." + ext;
                    } else if (!name.contains(".")) {
                        name = name + "." + ext;
                    }
                }
            }
        }
        return name;
    }

    private boolean streamUploadUri(Uri uri, File localFile, String nameOverride, boolean autoPhoto, boolean fromOutbox) {
        if (pcUrl == null || pcUrl.trim().isEmpty()) {
            if (!fromOutbox && !autoPhoto && uri != null) {
                savePendingFileUri(this, uri, nameOverride);
                sendToast("PC offline — saved to send later");
                broadcastState(true);
            }
            return false;
        }
        ContentResolver cr = getContentResolver();
        String name = (nameOverride != null && !nameOverride.trim().isEmpty())
            ? nameOverride.trim()
            : (localFile != null ? localFile.getName() : resolveDisplayName(cr, uri, "file_" + System.currentTimeMillis()));
        long size = -1;
        String mimeType = null;
        if (localFile != null && localFile.isFile()) {
            size = localFile.length();
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length()) {
                mimeType = android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
            }
        } else if (uri != null) {
            try { mimeType = cr.getType(uri); } catch (Exception ignored) {}
            try (Cursor c = cr.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int si = c.getColumnIndex(OpenableColumns.SIZE);
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
                }
            } catch (Exception ignored) {}
        }

        TransferEntry entry = new TransferEntry();
        entry.id = UUID.randomUUID().toString();
        entry.name = name;
        entry.size = Math.max(0, size);
        entry.localPath = localFile != null ? localFile.getAbsolutePath() : (uri != null ? uri.toString() : "");
        entry.status = "active";
        synchronized (sendList) { sendList.add(0, entry); }
        broadcastState(true);

        boolean ok = false;
        boolean shouldQueue = false;
        try {
            long resumeOffset = 0;
            if (size >= 0) {
                String chkUrl = pcUrl + "/api/upload/check?rel=" + enc(name) + "&size=" + size
                    + "&device_id=" + enc(deviceId) + "&sender=" + enc(deviceName);
                HttpURLConnection chk = (HttpURLConnection) new URL(chkUrl).openConnection();
                configureTimeouts(chk, 5000, 10000);
                applyAuth(chk);
                int chkCode = chk.getResponseCode();
                if (chkCode == 403) {
                    recordError(describeHttpError(chkCode));
                    entry.status = "blocked";
                    sendToast("Permission not granted");
                    broadcastState(true);
                    chk.disconnect();
                    return true;
                }
                if (chkCode == 200) {
                    JSONObject crJson = new JSONObject(readAllText(chk.getInputStream()));
                    if (crJson.optBoolean("skipped", false)) {
                        entry.status = "skipped";
                        entry.loaded = entry.size;
                        broadcastState(true);
                        chk.disconnect();
                        return true;
                    }
                } else {
                    recordError(describeHttpError(chkCode));
                }
                chk.disconnect();
                HttpURLConnection offC = null;
                try {
                    offC = (HttpURLConnection) new URL(pcUrl + "/api/upload/offset?rel=" + enc(name) + "&size=" + size).openConnection();
                    configureTimeouts(offC, 5000, 10000);
                    applyAuth(offC);
                    int offCode = offC.getResponseCode();
                    if (offCode == 200) {
                        long off = new JSONObject(readAllText(offC.getInputStream())).optLong("offset", 0);
                        if (off > 0 && off < size) {
                            resumeOffset = off;
                            entry.loaded = resumeOffset;
                        }
                    } else {
                        recordError(describeHttpError(offCode));
                    }
                } catch (Exception e) {
                    recordError(describeException(e));
                } finally {
                    if (offC != null) { try { offC.disconnect(); } catch (Exception ignored) {} }
                }
            }

            String upUrl = pcUrl + "/api/upload/stream?name=" + enc(name) + "&rel=" + enc(name)
                + "&size=" + Math.max(0, size) + "&offset=" + resumeOffset
                + "&device_id=" + enc(deviceId) + "&sender=" + enc(deviceName)
                + (autoPhoto ? "&auto_photo=1" : "");
            HttpURLConnection conn = (HttpURLConnection) new URL(upUrl).openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(60000);
            applyAuth(conn);
            if (mimeType != null && !mimeType.isEmpty()) conn.setRequestProperty("Content-Type", mimeType);
            if (size > 0) conn.setFixedLengthStreamingMode(size - resumeOffset);
            else conn.setChunkedStreamingMode(256 * 1024);

            long t0 = System.currentTimeMillis();
            long sent = resumeOffset;
            byte[] buf = new byte[256 * 1024];
            InputStream rawIs = (localFile != null && localFile.isFile())
                ? new FileInputStream(localFile)
                : cr.openInputStream(uri);
            try (InputStream is = rawIs; OutputStream os = conn.getOutputStream()) {
                if (is != null && resumeOffset > 0) {
                    long toSkip = resumeOffset;
                    while (toSkip > 0) {
                        long skipped = is.skip(toSkip);
                        if (skipped <= 0) {
                            if (is.read() == -1) break;
                            skipped = 1;
                        }
                        toSkip -= skipped;
                    }
                }
                int n;
                while (is != null && (n = is.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    sent += n;
                    entry.loaded = sent;
                    long dt = Math.max(50, System.currentTimeMillis() - t0);
                    entry.speedBps = ((sent - resumeOffset) * 1000L) / dt;
                    broadcastState(false);
                }
                os.flush();
            }

            int code = conn.getResponseCode();
            conn.disconnect();
            if (code == 403) {
                recordError(describeHttpError(code));
                entry.status = "blocked";
                sendToast("Permission not granted");
                ok = true;
            } else if (code >= 200 && code < 300) {
                clearError();
                entry.status = "done";
                entry.loaded = entry.size > 0 ? entry.size : sent;
                ok = true;
            } else {
                recordError(describeHttpError(code));
                entry.status = "error";
                shouldQueue = true;
            }
        } catch (Exception e) {
            recordError(describeException(e));
            entry.status = "error";
            shouldQueue = true;
        }
        if (shouldQueue && !fromOutbox && !autoPhoto && uri != null) {
            savePendingFileUri(this, uri, name);
            sendToast("PC offline — saved to send later");
        }
        broadcastState(true);
        return ok;
    }

    public void sendChatMessage(String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String cleanText = text.replace("\r\n", "\n").replace("\r", "\n");
        recordOwnClipText(cleanText);
        ioPool.execute(() -> {
            if (postChatTextToPc(cleanText)) {
                sendToast("Sent to PC");
            } else {
                savePendingText(this, cleanText);
                sendToast("PC offline — saved to send later");
                broadcastState(true);
            }
        });
    }

    private boolean postChatTextToPc(String cleanText) {
        String base = pcUrl;
        if (base == null || base.trim().isEmpty()) {
            recordError("No PC configured");
            return false;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/clipboard").openConnection();
            configureTimeouts(c, 5000, 10000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            applyAuth(c);
            JSONObject body = new JSONObject();
            body.put("text", cleanText);
            body.put("sender_name", deviceName);
            body.put("sender_type", "mobile");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            return checkResponseOk(c);
        } catch (Exception e) {
            recordError(describeException(e));
            return false;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private void ackClipboardDelivered(JSONArray ids) {
        ioPool.execute(() -> {
            String base = pcUrl;
            if (base == null || base.trim().isEmpty()) return;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(base + "/api/clipboard/delivered").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject body = new JSONObject();
                body.put("ids", ids);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                checkResponseOk(c);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
            }
        });
    }

    // ---- Persistent Phone -> PC Offline Outbox ----

    private static File outboxFile(Context ctx) {
        return new File(ctx.getFilesDir(), OUTBOX_FILE_NAME);
    }

    private static File outboxFilesDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), OUTBOX_FILES_DIR);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static JSONArray readOutboxArrayLocked(Context ctx) {
        File f = outboxFile(ctx);
        if (!f.isFile()) return new JSONArray();
        try (FileInputStream fis = new FileInputStream(f)) {
            String s = readAllText(fis);
            if (s != null && !s.trim().isEmpty()) return new JSONArray(s);
        } catch (Exception ignored) {}
        return new JSONArray();
    }

    private static void writeOutboxArrayLocked(Context ctx, JSONArray arr) {
        File target = outboxFile(ctx);
        File tmp = new File(ctx.getFilesDir(), OUTBOX_FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Exception ignored) {
            return;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            } catch (Exception ignored) {}
            try { tmp.delete(); } catch (Exception ignored) {}
        }
    }

    public static void savePendingText(Context ctx, String text) {
        if (ctx == null || text == null || text.trim().isEmpty()) return;
        String cleanText = text.replace("\r\n", "\n").replace("\r", "\n");
        recordOwnClipText(cleanText);
        synchronized (OUTBOX_LOCK) {
            try {
                JSONArray arr = readOutboxArrayLocked(ctx);
                JSONObject item = new JSONObject();
                item.put("id", "txt-" + UUID.randomUUID().toString());
                item.put("type", "text");
                item.put("text", cleanText);
                item.put("created_at", System.currentTimeMillis());
                arr.put(item);
                writeOutboxArrayLocked(ctx, arr);
            } catch (Exception ignored) {}
        }
    }

    public static void savePendingFileUri(Context ctx, Uri uri, String nameOverride) {
        if (ctx == null || uri == null) return;
        String id = "file-" + UUID.randomUUID().toString();
        String name = (nameOverride != null && !nameOverride.trim().isEmpty()) ? nameOverride.trim() : null;
        ContentResolver cr = ctx.getContentResolver();
        long size = -1;
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (name == null) {
                    int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (ni >= 0 && !c.isNull(ni)) {
                        String dn = c.getString(ni);
                        if (dn != null && !dn.trim().isEmpty()) name = dn.trim();
                    }
                }
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) {
            String seg = uri.getLastPathSegment();
            name = (seg != null && !seg.trim().isEmpty()) ? seg.replaceAll("[^A-Za-z0-9._-]", "_") : ("file_" + System.currentTimeMillis());
        }

        String savedPath = "";
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            savedPath = uri.getPath();
        } else if (size <= 50L * 1024 * 1024) {
            String safeName = name.replaceAll("[^A-Za-z0-9._-]", "_");
            File dest = new File(outboxFilesDir(ctx), id + "_" + safeName);
            try (InputStream is = cr.openInputStream(uri); FileOutputStream fos = new FileOutputStream(dest)) {
                if (is != null) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                    fos.flush();
                    savedPath = dest.getAbsolutePath();
                } else {
                    dest.delete();
                }
            } catch (Exception e) {
                try { dest.delete(); } catch (Exception ignored) {}
            }
        }
        if (savedPath.isEmpty()) {
            try {
                cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
        }

        synchronized (OUTBOX_LOCK) {
            try {
                JSONArray arr = readOutboxArrayLocked(ctx);
                JSONObject item = new JSONObject();
                item.put("id", id);
                item.put("type", "file");
                item.put("path", savedPath);
                item.put("uri", uri.toString());
                item.put("name", name);
                item.put("created_at", System.currentTimeMillis());
                arr.put(item);
                writeOutboxArrayLocked(ctx, arr);
            } catch (Exception ignored) {}
        }
    }

    public static int getPendingOutboxCount(Context ctx) {
        if (ctx == null) return 0;
        synchronized (OUTBOX_LOCK) {
            return readOutboxArrayLocked(ctx).length();
        }
    }

    public int getPendingOutboxCount() {
        return getPendingOutboxCount(this);
    }

    private static void removeOutboxItemById(Context ctx, String id) {
        if (id == null || id.isEmpty()) return;
        synchronized (OUTBOX_LOCK) {
            JSONArray arr = readOutboxArrayLocked(ctx);
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id"))) continue;
                if (o != null) next.put(o);
            }
            writeOutboxArrayLocked(ctx, next);
        }
    }

    public void flushOutboxNow() {
        if (pcUrl == null || pcUrl.trim().isEmpty()) return;
        if (!outboxFlushing.compareAndSet(false, true)) return;
        ioPool.execute(() -> {
            int sentCount = 0;
            try {
                while (running) {
                    String base = pcUrl;
                    if (base == null || base.trim().isEmpty()) break;
                    JSONObject head = null;
                    synchronized (OUTBOX_LOCK) {
                        JSONArray arr = readOutboxArrayLocked(this);
                        if (arr.length() > 0) head = arr.optJSONObject(0);
                    }
                    if (head == null) break;
                    String id = head.optString("id");
                    String type = head.optString("type", "text");
                    boolean ok = false;
                    if ("file".equals(type)) {
                        String path = head.optString("path", "");
                        String uriStr = head.optString("uri", "");
                        String name = head.optString("name", "");
                        File f = (!path.isEmpty() && new File(path).isFile()) ? new File(path) : null;
                        Uri u = !uriStr.isEmpty() ? Uri.parse(uriStr) : (f != null ? Uri.fromFile(f) : null);
                        if (f == null && u == null) {
                            removeOutboxItemById(this, id);
                            continue;
                        }
                        acquireTransferLocks();
                        try {
                            ok = streamUploadUri(u, f, name, false, true);
                        } finally {
                            releaseTransferLocks();
                        }
                        if (ok && f != null) {
                            try {
                                File dir = outboxFilesDir(this);
                                if (f.getCanonicalPath().startsWith(dir.getCanonicalPath())) {
                                    f.delete();
                                }
                            } catch (Exception ignored) {}
                        }
                    } else {
                        String txt = head.optString("text", "");
                        if (txt.trim().isEmpty()) {
                            removeOutboxItemById(this, id);
                            continue;
                        }
                        ok = postChatTextToPc(txt);
                    }
                    if (ok) {
                        removeOutboxItemById(this, id);
                        sentCount++;
                        broadcastState(true);
                    } else {
                        break;
                    }
                }
                if (sentCount > 0) {
                    sendToast("Sent " + sentCount + " queued item(s) to PC");
                }
            } finally {
                outboxFlushing.set(false);
                broadcastState(true);
            }
        });
    }

    // ---- Copied-Link Popup Notification ----

    public static String extractFirstUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String url = m.group().trim();
        while (url.length() > 8 && (url.endsWith(".") || url.endsWith(",") || url.endsWith(";") || url.endsWith("!") || url.endsWith("?"))) {
            url = url.substring(0, url.length() - 1);
        }
        return (url.startsWith("http://") || url.startsWith("https://")) ? url : null;
    }

    public static String shortUrlPreview(String url) {
        if (url == null) return "";
        try {
            URL u = new URL(url);
            String host = u.getHost();
            String path = u.getPath();
            String s = (host != null ? host : "") + (path != null && !path.equals("/") ? path : "");
            if (s.length() > 54) s = s.substring(0, 51) + "...";
            return s.isEmpty() ? url : s;
        } catch (Exception e) {
            return url.length() > 54 ? url.substring(0, 51) + "..." : url;
        }
    }

    public static void recordOwnClipText(String text) {
        if (text == null) return;
        String t = text.trim();
        if (t.isEmpty()) return;
        if (ownClipTexts.size() > 120) ownClipTexts.clear();
        ownClipTexts.add(t);
        String u = extractFirstUrl(t);
        if (u != null) ownClipTexts.add(u);
    }

    public static boolean isOwnClipText(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String u = url.trim();
        if (ownClipTexts.contains(u)) return true;
        synchronized (chatList) {
            for (ChatEntry ce : chatList) {
                if (ce.text == null) continue;
                String ct = ce.text.trim();
                if (u.equals(ct)) return true;
                String cu = extractFirstUrl(ct);
                if (u.equals(cu)) return true;
            }
        }
        return false;
    }

    private void registerClipboardWatcher() {
        if (clipListener != null) return;
        try {
            final ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) return;
            clipListener = () -> {
                if (!detectCopiedLinks) return;
                try {
                    if (!cm.hasPrimaryClip()) return;
                    ClipData cd = cm.getPrimaryClip();
                    if (cd == null || cd.getItemCount() <= 0) return;
                    CharSequence raw = cd.getItemAt(0).coerceToText(DropLaneService.this);
                    if (raw == null) return;
                    String url = extractFirstUrl(raw.toString());
                    if (url == null || url.equals(lastDetectedClip) || isOwnClipText(url)) return;
                    lastDetectedClip = url;
                    showLinkPopupNotif(url);
                } catch (Exception ignored) {}
            };
            cm.addPrimaryClipChangedListener(clipListener);
        } catch (Exception ignored) {}
    }

    private void unregisterClipboardWatcher() {
        if (clipListener == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.removePrimaryClipChangedListener(clipListener);
        } catch (Exception ignored) {}
        clipListener = null;
    }

    private void showLinkPopupNotif(String url) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(CH_LINK_POPUP, "Copied Link Popup", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Quick Send to PC action when you copy a URL");
                ch.enableVibration(true);
                ch.setShowBadge(false);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent sendIntent = new Intent(this, DropLaneService.class);
            sendIntent.setAction(ACTION_SEND_CLIP_URL);
            sendIntent.putExtra("clip_url", url);
            PendingIntent sendPi = PendingIntent.getService(this, NOTIF_LINK_POPUP_ID, sendIntent, piFlags);

            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent openPi = PendingIntent.getActivity(this, NOTIF_LINK_POPUP_ID + 1, openIntent, piFlags);

            String preview = shortUrlPreview(url);
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_LINK_POPUP)
                : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_notif)
                .setColor(0xFF0094C6)
                .setContentTitle("Link copied — Send to PC?")
                .setContentText(preview)
                .setStyle(new Notification.BigTextStyle().bigText(preview))
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setDefaults(Notification.DEFAULT_ALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
                .addAction(android.R.drawable.ic_menu_send, "Send to PC", sendPi);
            nm.notify(NOTIF_LINK_POPUP_ID, b.build());
        } catch (Exception ignored) {}
    }

    public void sendChatVoiceNote(File f) {
        if (f == null || f.length() <= 0 || pcUrl.isEmpty()) return;
        final File voice = f;
        ioPool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                sendToast("Sending voice note...");
                String name = voice.getName();
                String u = pcUrl + "/api/chat/media?name=" + enc(name)
                    + "&kind=audio&autosave=1&sender_name=" + enc(deviceName) + "&sender_type=mobile";
                conn = (HttpURLConnection) new URL(u).openConnection();
                configureTimeouts(conn, 8000, 30000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(65536);
                applyAuth(conn);
                byte[] buf = new byte[32768];
                try (java.io.FileInputStream is = new java.io.FileInputStream(voice); OutputStream os = conn.getOutputStream()) {
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                }
                if (checkResponseOk(conn)) sendToast("Voice note sent & saved on PC");
                else sendToast("Voice note failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
                sendToast("Voice note failed");
            } finally {
                if (conn != null) { try { conn.disconnect(); } catch (Exception ignored) {} }
                try { voice.delete(); } catch (Exception ignored) {}
            }
        });
    }

    public void sendChatFileUri(Uri uri) {
        if (uri == null || pcUrl.isEmpty()) return;
        ioPool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                ContentResolver cr = getContentResolver();
                String name = resolveDisplayName(cr, uri, "File_" + System.currentTimeMillis());
                String mimeType = null;
                try { mimeType = cr.getType(uri); } catch (Exception ignored) {}
                sendToast("Sending " + name + "...");
                String u = pcUrl + "/api/chat/media?name=" + enc(name)
                    + "&sender_name=" + enc(deviceName) + "&sender_type=mobile";
                conn = (HttpURLConnection) new URL(u).openConnection();
                configureTimeouts(conn, 8000, 60000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(65536);
                applyAuth(conn);
                if (mimeType != null && !mimeType.isEmpty()) conn.setRequestProperty("Content-Type", mimeType);
                byte[] buf = new byte[65536];
                try (InputStream is = cr.openInputStream(uri); OutputStream os = conn.getOutputStream()) {
                    int n;
                    while (is != null && (n = is.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                }
                if (!checkResponseOk(conn)) sendToast("Chat file failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
                sendToast("Chat file failed");
            } finally {
                if (conn != null) { try { conn.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public void togglePinChat(String id) {
        if (pcUrl.isEmpty() || id == null) return;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/clipboard/" + enc(id) + "/pin").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                applyAuth(c);
                if (!checkResponseOk(c)) sendToast("Pin failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public void deleteChatMessage(String id) {
        if (pcUrl.isEmpty() || id == null) return;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/clipboard/" + enc(id)).openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("DELETE");
                applyAuth(c);
                if (!checkResponseOk(c)) sendToast("Delete failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public void clearAllChat() {
        if (pcUrl.isEmpty()) return;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/clipboard").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("DELETE");
                applyAuth(c);
                if (!checkResponseOk(c)) sendToast("Clear chat failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public static void postPhoneNotification(String app, String title, String text, long ts) {
        postPhoneNotification(null, app, title, text, ts);
    }

    public static void postPhoneNotification(Context ctx, String app, String title, String text, long ts) {
        if (!allowNotifsToPc) return;
        if (ctx != null) {
            try {
                if (!ctx.getApplicationContext().getSharedPreferences("droplane", MODE_PRIVATE)
                        .getBoolean("allow_notifs_to_pc", true)) {
                    return;
                }
            } catch (Exception ignored) {}
        }
        String base = pcUrl;
        String tok = authToken;
        if (ctx != null && ((base == null || base.isEmpty()) || (tok == null || tok.isEmpty()))) {
            try {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences("droplane", MODE_PRIVATE);
                if (base == null || base.isEmpty()) base = sp.getString("pc_url", "");
                if (tok == null || tok.isEmpty()) tok = sp.getString("auth_token", "");
            } catch (Exception ignored) {}
        }
        String devId = deviceId;
        if (ctx != null && (devId == null || devId.isEmpty())) {
            try {
                devId = ctx.getApplicationContext().getSharedPreferences("droplane", MODE_PRIVATE).getString("device_id", "");
            } catch (Exception ignored) {}
        }
        if (base == null || base.isEmpty()) return;
        final String fBase = normalizeUrl(base);
        final String fTok = tok == null ? "" : tok;
        final String fDevId = devId == null ? "" : devId;
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(fBase + "/api/phone/notification").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                if (!fDevId.isEmpty()) c.setRequestProperty("x-droplane-device-id", fDevId);
                if (!fTok.isEmpty()) c.setRequestProperty("x-droplane-token", fTok);
                JSONObject b = new JSONObject();
                b.put("app", app);
                b.put("title", title);
                b.put("text", text);
                b.put("ts", ts);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                checkResponseOk(c);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        }, "DropLaneNotifPost").start();
    }

    public void savePhoneSettings(String saveDir, JSONArray rules) {
        if (pcUrl == null || pcUrl.isEmpty()) { sendToast("Connect to PC first"); return; }
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/phone/settings").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject b = new JSONObject();
                if (saveDir != null) b.put("save_dir", saveDir);
                if (rules != null) b.put("folder_rules", rules);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = c.getResponseCode();
                InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                JSONObject resp = new JSONObject(readAllText(is));
                if (code >= 400 || !resp.optBoolean("ok", false)) {
                    recordError(describeHttpError(code));
                    sendToast(resp.optString("error", "Could not save settings"));
                } else {
                    clearError();
                    if (resp.has("save_dir")) pcSaveDir = resp.optString("save_dir", "");
                    if (resp.has("folder_rules")) {
                        JSONArray ra = resp.optJSONArray("folder_rules");
                        if (ra != null) folderRules = ra;
                    }
                    sendToast("Saved on PC");
                }
                broadcastState(true);
            } catch (Exception e) {
                recordError(describeException(e));
                sendToast("Could not reach PC");
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public void sendPowerAction(String action) {
        sendPowerAction(action, 0);
    }

    public void sendPowerAction(String action, int minutes) {
        if (pcUrl.isEmpty()) { sendToast("Connect to PC first"); return; }
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/power").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject b = new JSONObject();
                b.put("action", action);
                if (minutes > 0) b.put("minutes", minutes);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = c.getResponseCode();
                InputStream es = code >= 400 ? c.getErrorStream() : c.getInputStream();
                JSONObject resp = new JSONObject(readAllText(es));
                if (code >= 400) {
                    recordError(describeHttpError(code));
                } else {
                    clearError();
                }
                if (code < 400 && resp.has("shutdown_at_ms")) {
                    shutdownAtMs = resp.isNull("shutdown_at_ms") ? 0L : resp.optLong("shutdown_at_ms", 0L);
                    broadcastState(true);
                }
                if (code < 400 && resp.has("keep_awake")) {
                    pcKeepAwake = resp.optBoolean("keep_awake", false);
                    broadcastState(true);
                }
                sendToast(resp.optString(code >= 400 ? "error" : "message", code >= 400 ? "Permission not granted" : "Done"));
            } catch (Exception e) {
                recordError(describeException(e));
                sendToast("Failed");
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    // ---- Phone Storage HTTP Server (Port 4748) ----
    private void runPhoneStorageServer() {
        try {
            phoneServer = new ServerSocket(PHONE_SERVER_PORT);
            while (running) {
                Socket sock = phoneServer.accept();
                ioPool.execute(() -> handlePhoneHttp(sock));
            }
        } catch (Exception ignored) {}
    }

    private void handlePhoneHttp(Socket sock) {
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            BufferedInputStream bis = new BufferedInputStream(s.getInputStream());
            StringBuilder hdr = new StringBuilder();
            int cur;
            while ((cur = bis.read()) != -1) {
                hdr.append((char) cur);
                if (hdr.length() > 8192 || hdr.toString().endsWith("\r\n\r\n")) break;
            }
            String reqLine = hdr.toString().split("\r\n")[0];
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String uri = parts[1];
            String pathOnly = uri.contains("?") ? uri.substring(0, uri.indexOf('?')) : uri;
            String query = uri.contains("?") ? uri.substring(uri.indexOf('?') + 1) : "";
            String relParam = getQueryParam(query, "path");

            OutputStream os = s.getOutputStream();
            if (pausedReceive) {
                byte[] err = "{\"ok\":false,\"error\":\"Permission not granted\"}".getBytes(StandardCharsets.UTF_8);
                os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                    + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(err);
                os.flush();
                return;
            }

            File root = Environment.getExternalStorageDirectory();
            File target = resolveSafeStorage(root, relParam);

            if ("/contacts/export".equals(pathOnly)) {
                if (!allowContactsSync) {
                    byte[] err = "{\"ok\":false,\"error\":\"Contacts sync disabled in phone Settings\"}".getBytes(StandardCharsets.UTF_8);
                    os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                        + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    os.write(err);
                    os.flush();
                    return;
                }
                if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    byte[] err = "{\"ok\":false,\"error\":\"Grant Contacts permission on phone first\"}".getBytes(StandardCharsets.UTF_8);
                    os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                        + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    os.write(err);
                    os.flush();
                    return;
                }
                byte[] csv = exportContactsCsvBytes();
                os.write(("HTTP/1.1 200 OK\r\nContent-Type: text/csv; charset=utf-8\r\nContent-Length: "
                    + csv.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(csv);
                os.flush();
                return;
            }

            if ("/contacts/import".equals(pathOnly)) {
                if (!allowContactsSync) {
                    byte[] err = "{\"ok\":false,\"error\":\"Contacts sync disabled in phone Settings\"}".getBytes(StandardCharsets.UTF_8);
                    os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                        + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    os.write(err);
                    os.flush();
                    return;
                }
                if (checkSelfPermission(android.Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    byte[] err = "{\"ok\":false,\"error\":\"Grant Contacts write permission on phone first\"}".getBytes(StandardCharsets.UTF_8);
                    os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                        + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    os.write(err);
                    os.flush();
                    return;
                }
                int clen = 0;
                for (String hl : hdr.toString().split("\r\n")) {
                    if (hl.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                        try { clen = Integer.parseInt(hl.substring(15).trim()); } catch (Exception ignored) {}
                    }
                }
                ByteArrayOutputStream reqBody = new ByteArrayOutputStream();
                byte[] rbuf = new byte[8192];
                int rem = clen > 0 ? Math.min(clen, 10 * 1024 * 1024) : 0;
                while (rem > 0) {
                    int nr = bis.read(rbuf, 0, Math.min(rbuf.length, rem));
                    if (nr <= 0) break;
                    reqBody.write(rbuf, 0, nr);
                    rem -= nr;
                }
                String csvStr = reqBody.toString("UTF-8");
                JSONObject impRes = importContactsCsv(csvStr);
                byte[] body = impRes.toString().getBytes(StandardCharsets.UTF_8);
                os.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(body);
                os.flush();
                return;
            }

            if (!allowBrowseFiles && ("/list".equals(pathOnly) || "/files".equals(pathOnly) || "/thumb".equals(pathOnly) || "/file".equals(pathOnly))) {
                byte[] err = "{\"ok\":false,\"error\":\"File browsing disabled in phone Settings\"}".getBytes(StandardCharsets.UTF_8);
                os.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: "
                    + err.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(err);
                os.flush();
                return;
            }

            if ("/list".equals(pathOnly) || "/files".equals(pathOnly)) {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("dir", relParam);
                JSONArray arr = new JSONArray();
                if (target != null && target.isDirectory()) {
                    File[] files = target.listFiles();
                    if (files != null) {
                        Arrays.sort(files, (a, b) -> {
                            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                            return a.getName().compareToIgnoreCase(b.getName());
                        });
                        String rootCan = root.getCanonicalPath();
                        for (File f : files) {
                            if (f.getName().startsWith(".")) continue;
                            String fCan = f.getCanonicalPath();
                            String rel = fCan.length() > rootCan.length() ? fCan.substring(rootCan.length()).replace('\\', '/') : "";
                            if (rel.startsWith("/")) rel = rel.substring(1);
                            JSONObject it = new JSONObject();
                            it.put("name", f.getName());
                            it.put("rel_path", rel);
                            it.put("is_dir", f.isDirectory());
                            it.put("size", f.isDirectory() ? 0 : f.length());
                            arr.put(it);
                        }
                    }
                }
                res.put("items", arr);
                byte[] body = res.toString().getBytes(StandardCharsets.UTF_8);
                os.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(body);
                os.flush();
            } else if ("/thumb".equals(pathOnly)) {
                if (target == null || !target.isFile()) {
                    os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    return;
                }
                byte[] jpg = makeThumbJpeg(target, 360);
                if (jpg == null || jpg.length == 0) {
                    os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    return;
                }
                os.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: "
                    + jpg.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(jpg);
                os.flush();
            } else if ("/file".equals(pathOnly)) {
                if (target == null || !target.isFile()) {
                    os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    return;
                }
                long len = target.length();
                String mime = guessMime(target.getName());
                os.write(("HTTP/1.1 200 OK\r\nContent-Type: " + mime + "\r\nContent-Length: "
                    + len + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[256 * 1024];
                try (FileInputStream fis = new FileInputStream(target)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                }
                os.flush();
            } else {
                os.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (Exception ignored) {}
    }

    private static String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase();
        int dot = lower.lastIndexOf('.');
        String ext = dot >= 0 ? lower.substring(dot + 1) : "";
        switch (ext) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "svg": return "image/svg+xml";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "mov": return "video/quicktime";
            case "mkv": return "video/x-matroska";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "ogg": return "audio/ogg";
            case "m4a": return "audio/mp4";
            case "pdf": return "application/pdf";
            case "txt": case "md": case "log": case "csv": case "json": case "xml": return "text/plain; charset=utf-8";
            default: return "application/octet-stream";
        }
    }

    private byte[] makeThumbJpeg(File f, int maxDim) {
        Bitmap bmp = null;
        try {
            String lower = f.getName().toLowerCase();
            boolean isVideo = lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".mkv")
                || lower.endsWith(".webm") || lower.endsWith(".3gp") || lower.endsWith(".m4v");
            if (isVideo) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(f.getAbsolutePath());
                    bmp = mmr.getFrameAtTime(0);
                } catch (Exception ignored) {
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            } else {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                int sample = 1;
                while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) sample *= 2;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
            }
            if (bmp == null) return null;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w <= 0 || h <= 0) return null;
            float scale = Math.min(1f, (float) maxDim / Math.max(w, h));
            if (scale < 1f) {
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            bmp.recycle();
            return bos.toByteArray();
        } catch (Exception e) {
            if (bmp != null) { try { bmp.recycle(); } catch (Exception ignored) {} }
            return null;
        }
    }

    private File resolveSafeStorage(File root, String rel) {
        try {
            String clean = rel == null ? "" : rel.replace('\\', '/');
            while (clean.startsWith("/")) clean = clean.substring(1);
            File target = clean.isEmpty() ? root : new File(root, clean);
            String rCan = root.getCanonicalPath();
            String tCan = target.getCanonicalPath();
            if (tCan.equals(rCan) || tCan.startsWith(rCan + File.separator)) return target;
        } catch (Exception ignored) {}
        return null;
    }

    private static String getQueryParam(String q, String key) {
        if (q == null || q.isEmpty()) return "";
        for (String p : q.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                try { return URLDecoder.decode(p.substring(eq + 1), "UTF-8"); } catch (Exception ignored) {}
            }
        }
        return "";
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 9999; i++) {
            File cand = new File(dir, stem + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return new File(dir, System.currentTimeMillis() + "_" + name);
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    private static String readAllText(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }

    private void playSound() {
        // Sound disabled after file transfers per user preference
    }

    private void sendToast(String msg) {
        Intent i = new Intent(ACTION_TOAST);
        i.setPackage(getPackageName());
        i.putExtra("msg", msg);
        sendBroadcast(i);
    }

    public void broadcastState(boolean force) {
        long now = System.currentTimeMillis();
        synchronized (notifyThrottleLock) {
            if (!force && (now - lastUiNotifyMs) < 120) return;
            lastUiNotifyMs = now;
        }
        Intent i = new Intent(ACTION_STATE);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    public void downloadChatMediaToPhone(String relUrl, String fileName) {
        if (pcUrl == null || pcUrl.isEmpty() || relUrl == null || relUrl.isEmpty()) return;
        ioPool.execute(() -> {
            try {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
                if (!dir.exists()) dir.mkdirs();
                String safeName = (fileName == null || fileName.trim().isEmpty()) ? ("DropLane_" + System.currentTimeMillis()) : fileName.trim();
                File dest = uniqueFile(dir, safeName);
                HttpURLConnection conn = (HttpURLConnection) new URL(pcUrl + relUrl).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(60000);
                applyAuth(conn);
                if (conn.getResponseCode() != 200) { sendToast("Download failed"); return; }
                byte[] buf = new byte[131072];
                try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(dest)) {
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                    fos.flush();
                }
                MediaScannerConnection.scanFile(this, new String[]{dest.getAbsolutePath()}, null, null);
                sendToast("Saved to Downloads/DropLane/" + dest.getName());
            } catch (Exception e) {
                sendToast("Download failed");
            }
        });
    }

    public void setAutoCameraSync(boolean en) {
        autoCameraSync = en;
        if (en) {
            autoCameraSinceSec = System.currentTimeMillis() / 1000L - 15;
            syncedPhotoIds.clear();
            if (connected) ioPool.execute(() -> checkNewPhotosToSend());
        }
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putBoolean("auto_camera_sync", en).apply();
        broadcastState(true);
        if (!pcUrl.isEmpty()) {
            ioPool.execute(() -> {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(pcUrl + "/api/phone/camera-sync").openConnection();
                    configureTimeouts(c, 5000, 10000);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    applyAuth(c);
                    JSONObject j = new JSONObject();
                    j.put("enabled", en);
                    j.put("device_id", deviceId);
                    try (OutputStream os = c.getOutputStream()) { os.write(j.toString().getBytes(StandardCharsets.UTF_8)); }
                    checkResponseOk(c);
                } catch (Exception e) {
                    recordError(describeException(e));
                } finally {
                    if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
                }
            });
        }
    }

    private void registerBatteryWatcher() {
        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                if (level < 0 || scale <= 0) return;
                int pct = Math.max(0, Math.min(100, (level * 100) / scale));
                boolean charging = plugged != 0;
                maybePostBattery(pct, charging, false);
            }
        };
        try {
            registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        } catch (Exception ignored) {}
    }

    private void reportBatteryNow(boolean force) {
        try {
            Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int plugged = bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                if (level >= 0 && scale > 0) {
                    maybePostBattery(Math.max(0, Math.min(100, (level * 100) / scale)), plugged != 0, force);
                }
            }
        } catch (Exception ignored) {}
    }

    private void maybePostBattery(int pct, boolean charging, boolean force) {
        boolean lowNow = pct <= 30 && !charging;
        if (lowNow && !batteryLowShown) {
            batteryLowShown = true;
            bgHandler.post(() -> showLocalBatteryLowNotif(pct));
        } else if (!lowNow && (pct > 30 || charging)) {
            batteryLowShown = false;
        }
        if (pcUrl == null || pcUrl.isEmpty()) {
            lastBattPct = pct;
            lastBattChg = charging;
            return;
        }
        long now = System.currentTimeMillis();
        boolean crossedLow = (pct <= 30 && !charging && (lastBattPct > 30 || lastBattPct < 0));
        if (!force && !crossedLow && Math.abs(pct - lastBattPct) < 2 && charging == lastBattChg && (now - lastBattSentMs) < 180000) {
            return;
        }
        lastBattPct = pct;
        lastBattChg = charging;
        lastBattSentMs = now;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/phone/battery").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject b = new JSONObject();
                b.put("level", pct);
                b.put("charging", charging);
                b.put("device_name", deviceName);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                checkResponseOk(c);
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    private void showLocalBatteryLowNotif(int pct) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH_BATTERY, "DropLane Battery Alert", NotificationManager.IMPORTANCE_HIGH);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
            PendingIntent pi = PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            String title = "Battery Low — " + pct + "%";
            String body = "Battery is below 30%. Please connect charger.";
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH_BATTERY)
                : new Notification.Builder(this);
            b.setSmallIcon(R.mipmap.ic_launcher)
             .setContentIntent(pi)
             .setAutoCancel(true)
             .setColor(0xFFDC2626)
             .setColorized(true);
            try {
                RemoteViews rv = new RemoteViews(getPackageName(), R.layout.notif_battery_low);
                rv.setTextViewText(R.id.notif_bat_title, title);
                rv.setTextViewText(R.id.notif_bat_text, body);
                b.setCustomContentView(rv);
                b.setCustomBigContentView(rv);
                b.setStyle(new Notification.DecoratedCustomViewStyle());
            } catch (Exception e) {
                b.setContentTitle(title).setContentText(body);
            }
            nm.notify(102, b.build());
        } catch (Exception ignored) {}
    }

    private void registerCameraWatcher() {
        cameraObserver = new ContentObserver(bgHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (!autoCameraSync || pcUrl == null || pcUrl.isEmpty()) return;
                bgHandler.postDelayed(() -> ioPool.execute(() -> checkNewPhotosToSend()), 700);
            }
        };
        try {
            getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, cameraObserver);
        } catch (Exception ignored) {}
        if (!cameraPollStarted) {
            cameraPollStarted = true;
            bgHandler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (running && autoCameraSync && connected) {
                        ioPool.execute(() -> checkNewPhotosToSend());
                    }
                    bgHandler.postDelayed(this, 7000);
                }
            }, 4000);
        }
    }

    private void checkNewPhotosToSend() {
        if (!autoCameraSync || pcUrl == null || pcUrl.isEmpty() || !connected) return;
        long since = autoCameraSinceSec > 0 ? autoCameraSinceSec : (bootEpochSec - 20);
        if (since <= 0) since = System.currentTimeMillis() / 1000L - 20;
        try {
            String[] cols = Build.VERSION.SDK_INT >= 29
                ? new String[]{
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATA,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.SIZE,
                    "is_pending"
                }
                : new String[]{
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATA,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.SIZE
                };
            try (Cursor c = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cols,
                MediaStore.Images.Media.DATE_ADDED + " >= ?",
                new String[]{String.valueOf(Math.max(0, since - 5))},
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )) {
                if (c == null) return;
                int count = 0;
                while (c.moveToNext() && count < 15) {
                    count++;
                    long id = c.getLong(0);
                    String path = c.getString(1);
                    String name = c.getString(2);
                    long added = c.getLong(3);
                    long size = c.getLong(4);
                    int pending = (Build.VERSION.SDK_INT >= 29 && cols.length > 5) ? c.getInt(5) : 0;
                    if (pending == 1 || size <= 0) continue;
                    if (added < (since - 5)) continue;
                    String lowPath = path == null ? "" : path.toLowerCase();
                    String lowName = name == null ? "" : name.toLowerCase();
                    if (lowName.startsWith(".pending") || lowPath.contains("droplane") || lowPath.contains(".trashed") || lowPath.contains("thumbnail")) {
                        continue;
                    }
                    if (syncedPhotoIds.contains(id)) continue;
                    syncedPhotoIds.add(id);
                    Uri itemUri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                    uploadQueue.offer(new UploadJob(itemUri, true));
                    sendToast("Cam Sync: Uploading " + (name != null ? name : "photo"));
                }
            }
        } catch (Exception ignored) {}
    }

    public void togglePcSpeakerOnPhone() {
        if (pcSpeakerOnPhone) stopPcSpeaker();
        else startPcSpeaker();
    }

    private void showIncomingPopupNotif(String tag, String title, String body, String tab) {
        showIncomingPopupNotif(tag, title, body, tab, null);
    }

    private void showIncomingPopupNotif(String tag, String title, String body, String tab, String openFilePath) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            String chId = "droplane_incoming_v2";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(chId, "Incoming Files & Messages", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Minimal heads-up alerts when files or messages arrive from PC");
                ch.enableVibration(true);
                ch.setShowBadge(true);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }
            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (tab != null) openIntent.putExtra("open_tab", tab);
            if (openFilePath != null) openIntent.putExtra("open_file", openFilePath);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getActivity(this, Math.abs(tag.hashCode()), openIntent, flags);

            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, chId)
                : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_notif)
                .setColor(0xFF0094C6)
                .setContentTitle(title != null && !title.isEmpty() ? title : "DropLane")
                .setContentText(body != null ? body : "")
                .setStyle(new Notification.BigTextStyle().bigText(body != null ? body : ""))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setDefaults(Notification.DEFAULT_ALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_MESSAGE);
            if (openFilePath != null) {
                b.addAction(android.R.drawable.ic_menu_view, "Open", pi);
            }
            nm.notify(tag.hashCode() & 0x7FFFFFFF, b.build());
        } catch (Exception ignored) {}
    }

    public void setAudioBufferMode(int mode) {
        audioBufferMode = Math.max(0, Math.min(2, mode));
        getSharedPreferences("droplane", MODE_PRIVATE).edit().putInt("audio_buffer_mode", audioBufferMode).apply();
        broadcastState(true);
    }

    public void setPhoneAudioVolume(int level, Boolean muted) {
        phoneAudioVolPct = Math.max(0, Math.min(100, level));
        if (muted != null) phoneAudioMuted = muted;
        getSharedPreferences("droplane", MODE_PRIVATE).edit()
            .putInt("phone_audio_vol", phoneAudioVolPct)
            .putBoolean("phone_audio_muted", phoneAudioMuted)
            .apply();
        applyPhoneAudioVolume();
        broadcastState(true);
    }

    private void applyPhoneAudioVolume() {
        AudioTrack t = activeAudioTrack;
        if (t == null) return;
        try {
            float gain = phoneAudioMuted ? 0f : (phoneAudioVolPct / 100f);
            t.setVolume(Math.max(0f, Math.min(1f, gain)));
        } catch (Exception ignored) {}
    }

    public void setPcVolume(int level, Boolean muted) {
        if (pcUrl == null || pcUrl.isEmpty()) return;
        pcVolumePct = Math.max(0, Math.min(100, level));
        if (muted != null) pcVolumeMuted = muted;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/audio/volume").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject b = new JSONObject();
                b.put("level", pcVolumePct);
                if (muted != null) b.put("muted", muted);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (checkResponseOk(c)) {
                    JSONObject r = new JSONObject(readAllText(c.getInputStream()));
                    pcVolumePct = r.optInt("level", pcVolumePct);
                    pcVolumeMuted = r.optBoolean("muted", pcVolumeMuted);
                    broadcastState(true);
                }
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    public void refreshPcVolume() {
        if (pcUrl == null || pcUrl.isEmpty()) return;
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/audio/volume").openConnection();
                configureTimeouts(c, 5000, 10000);
                applyAuth(c);
                if (checkResponseOk(c)) {
                    JSONObject r = new JSONObject(readAllText(c.getInputStream()));
                    pcVolumePct = r.optInt("level", pcVolumePct);
                    pcVolumeMuted = r.optBoolean("muted", pcVolumeMuted);
                    broadcastState(true);
                }
            } catch (Exception e) {
                recordError(describeException(e));
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    private void registerSmsWatcher() {
        smsObserver = new ContentObserver(bgHandler) {
            @Override
            public void onChange(boolean selfChange) {
                if (!allowSmsToPc || pcUrl == null || pcUrl.isEmpty()) return;
                bgHandler.removeCallbacks(smsSyncDebounced);
                bgHandler.postDelayed(smsSyncDebounced, 800);
            }
        };
        try {
            getContentResolver().registerContentObserver(Uri.parse("content://sms"), true, smsObserver);
        } catch (Exception ignored) {}
    }

    public void sendMediaAction(String action) {
        if (pcUrl == null || pcUrl.isEmpty()) { sendToast("Connect to PC first"); return; }
        ioPool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(pcUrl + "/api/media/control").openConnection();
                configureTimeouts(c, 5000, 10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                applyAuth(c);
                JSONObject b = new JSONObject();
                b.put("action", action);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (!checkResponseOk(c)) sendToast("Media control failed: " + lastError);
            } catch (Exception e) {
                recordError(describeException(e));
                sendToast("PC unreachable");
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            }
        });
    }

    private String lookupContactName(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) return "";
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return "";
        }
        try {
            Uri uri = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber));
            try (Cursor c = getContentResolver().query(uri, new String[]{android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    return n != null ? n : "";
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    public void syncAllSmsMessages() {
        if (!allowSmsToPc || pcUrl == null || pcUrl.isEmpty()) return;
        try {
            if (checkSelfPermission(android.Manifest.permission.READ_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            android.database.Cursor c = getContentResolver().query(
                Uri.parse("content://sms"),
                new String[]{"_id", "address", "body", "date", "type"},
                null, null, "date DESC"
            );
            if (c == null) return;
            java.util.HashMap<String, String> contactCache = new java.util.HashMap<>();
            JSONArray arr = new JSONArray();
            int count = 0;
            try {
                while (c.moveToNext() && count < 1000) {
                    JSONObject o = new JSONObject();
                    o.put("id", String.valueOf(c.getLong(0)));
                    String addr = c.getString(1);
                    String safeAddr = addr != null ? addr : "";
                    o.put("address", safeAddr);
                    String cname = contactCache.get(safeAddr);
                    if (cname == null) {
                        cname = lookupContactName(safeAddr);
                        contactCache.put(safeAddr, cname);
                    }
                    o.put("contact_name", cname);
                    String body = c.getString(2);
                    o.put("body", body != null ? body : "");
                    o.put("ts", c.getLong(3));
                    o.put("msg_type", c.getInt(4));
                    arr.put(o);
                    count++;
                }
            } finally {
                c.close();
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(pcUrl + "/api/phone/sms-sync").openConnection();
                configureTimeouts(conn, 6000, 12000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                applyAuth(conn);
                JSONObject payload = new JSONObject();
                payload.put("messages", arr);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }
                checkResponseOk(conn);
            } finally {
                if (conn != null) { try { conn.disconnect(); } catch (Exception ignored) {} }
            }
        } catch (Exception e) {
            recordError(describeException(e));
        }
    }

    private void acquireIdleAndMulticastLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                if (multicastLock == null || !multicastLock.isHeld()) {
                    multicastLock = wm.createMulticastLock("DropLaneBeacon");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
                if (keepBgActive && (idleWifiLock == null || !idleWifiLock.isHeld())) {
                    int wmode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    idleWifiLock = wm.createWifiLock(wmode, "DropLane:IdleLinkWifi");
                    idleWifiLock.setReferenceCounted(false);
                    idleWifiLock.acquire();
                }
            }
        } catch (Exception ignored) {}
    }

    private void releaseIdleAndMulticastLocks() {
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) {}
        try { if (idleWifiLock != null && idleWifiLock.isHeld()) idleWifiLock.release(); } catch (Exception ignored) {}
    }

    private void acquireAudioLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && (audioWakeLock == null || !audioWakeLock.isHeld())) {
                audioWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropLane:PcAudioWake");
                audioWakeLock.setReferenceCounted(false);
                audioWakeLock.acquire(6 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) {}
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && (audioWifiLock == null || !audioWifiLock.isHeld())) {
                int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                audioWifiLock = wm.createWifiLock(mode, "DropLane:PcAudioWifi");
                audioWifiLock.setReferenceCounted(false);
                audioWifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseAudioLocks() {
        try { if (audioWakeLock != null && audioWakeLock.isHeld()) audioWakeLock.release(); } catch (Exception ignored) {}
        try { if (audioWifiLock != null && audioWifiLock.isHeld()) audioWifiLock.release(); } catch (Exception ignored) {}
    }

    private void acquireTransferLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && (transferWakeLock == null || !transferWakeLock.isHeld())) {
                transferWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropLane:TransferWake");
                transferWakeLock.setReferenceCounted(false);
                transferWakeLock.acquire(30 * 60 * 1000L);
            }
        } catch (Exception ignored) {}
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && (transferWifiLock == null || !transferWifiLock.isHeld())) {
                int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                transferWifiLock = wm.createWifiLock(mode, "DropLane:TransferWifi");
                transferWifiLock.setReferenceCounted(false);
                transferWifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseTransferLocks() {
        try { if (transferWakeLock != null && transferWakeLock.isHeld()) transferWakeLock.release(); } catch (Exception ignored) {}
        try { if (transferWifiLock != null && transferWifiLock.isHeld()) transferWifiLock.release(); } catch (Exception ignored) {}
    }

    private InputStream openPcAudioStream(String urlStr) throws Exception {
        URL u = new URL(urlStr);
        boolean isHttps = "https".equalsIgnoreCase(u.getProtocol());
        if (!isHttps) {
            // Try ultra-low-latency direct TCP port 4752 first on LAN/Tailscale
            try {
                Socket sock = new Socket();
                sock.connect(new java.net.InetSocketAddress(u.getHost(), AUDIO_OUT_PORT), 2200);
                sock.setTcpNoDelay(true);
                sock.setReceiveBufferSize(128 * 1024);
                sock.setSoTimeout(8000);
                return new InputStream() {
                    final InputStream inner = sock.getInputStream();
                    @Override public int read() throws java.io.IOException { return inner.read(); }
                    @Override public int read(byte[] b, int off, int len) throws java.io.IOException { return inner.read(b, off, len); }
                    @Override public void close() throws java.io.IOException { sock.close(); }
                };
            } catch (Exception ignored) {
                // Fall back to HTTP /api/audio/stream (works across firewalls & tunnels!)
            }
        }
        String streamUrl = urlStr + "/api/audio/stream" + (authToken.isEmpty() ? "" : "?key=" + enc(authToken) + "&token=" + enc(authToken));
        HttpURLConnection conn = (HttpURLConnection) new URL(streamUrl).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(12000);
        applyAuth(conn);
        if (conn.getResponseCode() != 200) throw new java.io.IOException("HTTP " + conn.getResponseCode());
        return new InputStream() {
            final InputStream inner = conn.getInputStream();
            @Override public int read() throws java.io.IOException { return inner.read(); }
            @Override public int read(byte[] b, int off, int len) throws java.io.IOException { return inner.read(b, off, len); }
            @Override public void close() throws java.io.IOException {
                try { inner.close(); } catch (Exception ignored) {}
                conn.disconnect();
            }
        };
    }

    private void startPcSpeaker() {
        if (pcUrl == null || pcUrl.isEmpty()) { sendToast("Connect to PC first"); return; }
        stopPcSpeaker();
        pcSpeakerOnPhone = true;
        try {
            acquireAudioLocks();
            startAudioForeground();
            refreshPcVolume();
            broadcastState(true);

            speakerThread = new Thread(() -> {
            AudioTrack track = null;
            final int rate = AUDIO_SAMPLE_RATE; // 32000 Hz mono 16-bit LE (64000 bytes/s)
            final int bytesPerSec = rate * 2;
            final int frameBytes = 1280; // 20ms frame
            final int prebufFrames = audioBufferMode == 0 ? 6 : (audioBufferMode == 2 ? 24 : 13); // 120ms / 260ms / 480ms
            final LinkedBlockingQueue<byte[]> jitterQueue = new LinkedBlockingQueue<>(60);
            final java.util.concurrent.atomic.AtomicBoolean streamLive = new java.util.concurrent.atomic.AtomicBoolean(true);
            Thread readerThread = null;

            try {
                int minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int bufSize = Math.max(minBuf * 4, bytesPerSec); // 1 full second ring cushion in AudioTrack
                track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
                activeAudioTrack = track;
                applyPhoneAudioVolume();
                sendToast("PC Audio playing on Phone");

                // Dedicated network reader thread fills bounded jitterQueue with strictly EVEN 16-bit PCM frames
                readerThread = new Thread(() -> {
                    int backoffMs = 250;
                    byte[] raw = new byte[4096];
                    byte[] accum = new byte[frameBytes];
                    int accumLen = 0;
                    while (running && pcSpeakerOnPhone && streamLive.get()) {
                        InputStream is = null;
                        try {
                            is = openPcAudioStream(pcUrl);
                            backoffMs = 250;
                            while (running && pcSpeakerOnPhone && streamLive.get()) {
                                int n = is.read(raw);
                                if (n <= 0) break;
                                int off = 0;
                                while (off < n) {
                                    int take = Math.min(frameBytes - accumLen, n - off);
                                    System.arraycopy(raw, off, accum, accumLen, take);
                                    accumLen += take;
                                    off += take;
                                    if (accumLen == frameBytes) {
                                        if (!jitterQueue.offer(Arrays.copyOf(accum, frameBytes))) {
                                            jitterQueue.poll(); // drop oldest frame to stay real-time
                                            jitterQueue.offer(Arrays.copyOf(accum, frameBytes));
                                        }
                                        accumLen = 0;
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                            // Brief Wi-Fi drop — seamlessly reconnect forever until stopped!
                        } finally {
                            try { if (is != null) is.close(); } catch (Exception ignored) {}
                            accumLen = 0; // discard partial sample on socket reset
                        }
                        if (!running || !pcSpeakerOnPhone || !streamLive.get()) break;
                        try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                        backoffMs = Math.min(2000, backoffMs + 300);
                    }
                }, "DropLanePcAudioReader");
                readerThread.start();

                // Wait for initial jitter pre-buffer before starting playback
                long preWaitEnd = System.currentTimeMillis() + 3000;
                while (running && pcSpeakerOnPhone && jitterQueue.size() < prebufFrames && System.currentTimeMillis() < preWaitEnd) {
                    Thread.sleep(20);
                }
                track.play();
                byte[] silenceFrame = new byte[frameBytes];
                int emptyStreak = 0;
                while (running && pcSpeakerOnPhone) {
                    byte[] chunk = jitterQueue.poll(25, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (chunk != null) {
                        emptyStreak = 0;
                        track.write(chunk, 0, chunk.length);
                    } else {
                        emptyStreak++;
                        track.write(silenceFrame, 0, silenceFrame.length);
                        // After a short outage, gently re-fill prebuffer when audio resumes
                        if (emptyStreak > 40 && jitterQueue.size() < prebufFrames) {
                            emptyStreak = 0;
                            long rw = System.currentTimeMillis() + 600;
                            while (running && pcSpeakerOnPhone && jitterQueue.size() < Math.min(6, prebufFrames) && System.currentTimeMillis() < rw) {
                                Thread.sleep(15);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                if (pcSpeakerOnPhone) sendToast("PC Audio unavailable");
            } finally {
                streamLive.set(false);
                if (readerThread != null) readerThread.interrupt();
                pcSpeakerOnPhone = false;
                activeAudioTrack = null;
                releaseAudioLocks();
                try { if (track != null) { track.stop(); track.release(); } } catch (Exception ignored) {}
                startQuietLinkForeground();
                broadcastState(true);
            }
        }, "DropLanePcSpeaker");
            speakerThread.start();
        } catch (Throwable t) {
            pcSpeakerOnPhone = false;
            releaseAudioLocks();
            throw t;
        }
    }

    public void stopPcSpeaker() {
        pcSpeakerOnPhone = false;
        Thread t = speakerThread;
        speakerThread = null;
        if (t != null) t.interrupt();
        broadcastState(true);
    }

    public void stopAllWirelessAudio() {
        stopPcSpeaker();
    }
}
