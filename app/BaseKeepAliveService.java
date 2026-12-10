package jp.kinako.house;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.webkit.CookieManager;
import android.webkit.WebView;

/**
 * Foreground Service running inside each tab's process (:tab1 .. :tab3).
 * Keeps the process, CPU (PARTIAL_WAKE_LOCK), WebView JS timers, and the
 * outbound Muse VM automation bridge alive even when the phone screen is off.
 */
public abstract class BaseKeepAliveService extends Service {

    public static final String ACTION_START = "jp.kinako.house.action.START_KEEP_ALIVE";
    public static final String ACTION_STOP = "jp.kinako.house.action.STOP_KEEP_ALIVE";
    public static final String ACTION_RELOAD_BRIDGE = "jp.kinako.house.action.RELOAD_BRIDGE";
    public static final String ACTION_PAUSE_BRIDGE = "jp.kinako.house.action.PAUSE_BRIDGE";
    public static final String ACTION_RESUME_BRIDGE = "jp.kinako.house.action.RESUME_BRIDGE";
    public static final String EXTRA_TAB_NAME = "tab_name";

    private static final String CHANNEL_ID = "house_keep_alive";
    private static final long HEARTBEAT_MS = 30_000L;
    /** If the bridge is running but its poll loop has not iterated for this
     *  long, the heartbeat restarts it (poll-stall watchdog). */
    private static final long BRIDGE_WATCHDOG_STALE_MS = 90_000L;

    private static volatile BrowserBridgeClient activeBridgeClient;

    protected abstract int tabIndex();

    protected abstract Class<?> activityClass();

    private String currentTabName;
    private PowerManager.WakeLock wakeLock;
    private Handler heartbeatHandler;
    private BrowserBridgeClient bridgeClient;

    public static String getCurrentBridgeStatus() {
        BrowserBridgeClient c = activeBridgeClient;
        return c != null ? c.getStatusMessage() : "未起動（常駐OFF）";
    }

    public static boolean isBridgePaused() {
        BrowserBridgeClient c = activeBridgeClient;
        return c != null && c.isPaused();
    }

    /** e.g. "22:41 read ✓", or null if no command has completed yet. */
    public static String getLastOperationSummary() {
        BrowserBridgeClient c = activeBridgeClient;
        return c != null ? c.getLastOperationSummary() : null;
    }

    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            TabWebViewHolder holder = TabWebViewHolder.peek();
            if (holder != null && holder.isKeepAliveEnabled()) {
                holder.keepWebViewsRunning();
                WebView browser = holder.getBrowserWebView();
                if (browser != null && browser.getUrl() != null) {
                    browser.evaluateJavascript("void(0);", null);
                }
                WebView muse = holder.getMuseWebView();
                if (muse != null && muse.getUrl() != null) {
                    muse.evaluateJavascript("void(0);", null);
                }
                CookieManager.getInstance().flush();
            }
            BrowserBridgeClient bc = bridgeClient;
            if (bc != null && bc.isRunning()) {
                long lastPoll = bc.getLastPollAtMs();
                if (lastPoll > 0L
                        && System.currentTimeMillis() - lastPoll >= BRIDGE_WATCHDOG_STALE_MS) {
                    // The poll loop looks stalled (e.g. frozen by power saving
                    // while this service stayed alive). Restart it.
                    // startOrReload() re-stamps lastPollAtMs, so this cannot
                    // fire twice in a row for the same stall.
                    bc.startOrReload();
                }
            }
            if (heartbeatHandler != null) {
                heartbeatHandler.postDelayed(this, HEARTBEAT_MS);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        TabWebViewHolder.ensureDataDirectorySuffix(tabIndex());
        heartbeatHandler = new Handler(Looper.getMainLooper());
        bridgeClient = new BrowserBridgeClient(getApplicationContext(), tabIndex());
        activeBridgeClient = bridgeClient;
        bridgeClient.setOperationListener(new Runnable() {
            @Override
            public void run() {
                // Fires on a bridge thread after each completed command:
                // refresh the notification's "直近" line and the app banner.
                heartbeatHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshForegroundNotification();
                        TabWebViewHolder holder = TabWebViewHolder.peek();
                        if (holder != null) {
                            holder.notifyBridgeStateChanged();
                        }
                    }
                });
            }
        });
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopSelfCleanly();
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD_BRIDGE.equals(action)) {
            if (bridgeClient != null) {
                bridgeClient.startOrReload();
            }
            refreshForegroundNotification();
            return START_STICKY;
        }
        if (ACTION_PAUSE_BRIDGE.equals(action) || ACTION_RESUME_BRIDGE.equals(action)) {
            if (bridgeClient != null) {
                bridgeClient.setPaused(ACTION_PAUSE_BRIDGE.equals(action));
            }
            refreshForegroundNotification();
            TabWebViewHolder holder = TabWebViewHolder.peek();
            if (holder != null) {
                holder.notifyBridgeStateChanged();
            }
            return START_STICKY;
        }

        String tabName = intent != null ? intent.getStringExtra(EXTRA_TAB_NAME) : null;
        if (tabName == null || tabName.trim().isEmpty()) {
            tabName = "タブ" + tabIndex();
        }
        currentTabName = tabName;

        Notification notification = buildNotification(tabName);
        int notificationId = 2000 + tabIndex();
        try {
            startForegroundCompat(notificationId, notification);
        } catch (RuntimeException e) {
            stopSelfCleanly();
            return START_NOT_STICKY;
        }

        acquireWakeLock();

        TabWebViewHolder holder = TabWebViewHolder.getOrCreate(getApplicationContext(), tabIndex());
        if (!holder.isMuseLoaded()) {
            holder.getMuseWebView().loadUrl("https://muse.ai/");
            holder.markMuseLoaded();
        }
        holder.setKeepAliveEnabled(true);
        holder.keepWebViewsRunning();

        if (bridgeClient != null) {
            bridgeClient.startOrReload();
        }

        heartbeatHandler.removeCallbacks(heartbeatTask);
        heartbeatHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);

        return START_STICKY;
    }

    @Override
    public void onTimeout(int startId) {
        handleSystemTimeout();
    }

    public void onTimeout(int startId, int fgsType) {
        handleSystemTimeout();
    }

    private void handleSystemTimeout() {
        notifyTimeoutStopped();
        stopSelfCleanly();
    }

    private void notifyTimeoutStopped() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        String tabName = (currentTabName != null && !currentTabName.isEmpty())
                ? currentTabName : ("タブ" + tabIndex());
        Intent openIntent = new Intent(this, activityClass());
        openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPending = PendingIntent.getActivity(this, 200 + tabIndex(), openIntent, piFlags);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("パーク (" + tabName + ") 常駐を自動停止しました")
                .setContentText("OSの連続実行上限に達しました。再開するにはアプリを開いてください")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build();
        nm.notify(3000 + tabIndex(), notif);
    }

    /**
     * FOREGROUND_SERVICE_TYPE_SPECIAL_USE exists only on API 34+.
     * On API 26-33 the typed startForeground overload must not be used with
     * that constant, so fall back to the classic 2-arg call (the manifest's
     * specialUse declaration is simply ignored on those versions).
     */
    private void startForegroundCompat(int notificationId, Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(notificationId, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(notificationId, notification);
        }
    }

    /**
     * After a bridge-config reload, rebuild the foreground notification so its
     * text reflects the latest config (e.g. bridge ready vs. not configured).
     * Only done while this service is actually running in the foreground.
     */
    private void refreshForegroundNotification() {
        if (currentTabName == null) {
            return;
        }
        try {
            startForegroundCompat(2000 + tabIndex(), buildNotification(currentTabName));
        } catch (RuntimeException ignored) {
        }
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "バックグラウンド常駐",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("画面オフ中も Muse・アプリ内ブラウザ・自動操作ブリッジの動作を維持します");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(String tabName) {
        Intent openIntent = new Intent(this, activityClass());
        openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPending = PendingIntent.getActivity(this, tabIndex(), openIntent, piFlags);

        Intent stopIntent = new Intent(this, getClass());
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 100 + tabIndex(), stopIntent, piFlags);

        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                "停止",
                stopPending).build();

        BridgeConfig cfg = BridgeConfig.load(getApplicationContext(), tabIndex());
        boolean paused = bridgeClient != null && bridgeClient.isPaused();
        String lastOp = bridgeClient != null ? bridgeClient.getLastOperationSummary() : null;
        String contentText;
        if (!cfg.isReady()) {
            contentText = "画面オフでもアプリ内ブラウザ・Muse の動作を維持しています";
        } else if (paused) {
            contentText = "ブリッジ一時停止中（常駐は継続しています）";
        } else {
            contentText = "ブリッジ待機中" + (lastOp != null ? "｜直近 " + lastOp : "");
        }

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("パーク (" + tabName + ") 常駐中")
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(openPending);
        if (cfg.isReady()) {
            Intent pauseIntent = new Intent(this, getClass());
            pauseIntent.setAction(paused ? ACTION_RESUME_BRIDGE : ACTION_PAUSE_BRIDGE);
            PendingIntent pausePending = PendingIntent.getService(
                    this, 300 + tabIndex(), pauseIntent, piFlags);
            builder.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, paused
                            ? android.R.drawable.ic_media_play
                            : android.R.drawable.ic_media_pause),
                    paused ? "再開" : "一時停止",
                    pausePending).build());
        }
        builder.addAction(stopAction);
        return builder.build();
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "jp.kinako.house:tab" + tabIndex() + "_keepalive");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
        wakeLock = null;
    }

    private void stopSelfCleanly() {
        if (bridgeClient != null) {
            bridgeClient.stop();
        }
        TabWebViewHolder holder = TabWebViewHolder.peek();
        if (holder != null) {
            holder.setKeepAliveEnabled(false);
        }
        if (heartbeatHandler != null) {
            heartbeatHandler.removeCallbacks(heartbeatTask);
        }
        releaseWakeLock();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (bridgeClient != null) {
            bridgeClient.stop();
        }
        if (activeBridgeClient == bridgeClient) {
            activeBridgeClient = null;
        }
        if (heartbeatHandler != null) {
            heartbeatHandler.removeCallbacks(heartbeatTask);
        }
        releaseWakeLock();
        TabWebViewHolder holder = TabWebViewHolder.peek();
        if (holder != null) {
            holder.setKeepAliveEnabled(false);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
