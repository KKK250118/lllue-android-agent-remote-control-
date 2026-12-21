package com.lllue.bridge;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Foreground service: HTTP server + power management.
 *
 * 2.0 “息屏待命”: PARTIAL_WAKE_LOCK keeps the HTTP server reachable while the
 * screen is off. An execution command wakes the screen (SCREEN_DIM_WAKE_LOCK
 * with ACQUIRE_CAUSES_WAKEUP), best-effort dismisses a non-secure keyguard,
 * waits for the UI, runs, then an idle timer releases the screen lock so the
 * tablet goes back to sleep. NOTE: the screen IS on while executing; this is
 * not full black-screen control (that needs a virtual display / Shizuku).
 * A secure lock screen (PIN/pattern) cannot be dismissed.
 */
public class BridgeService extends Service {
    private static final String TAG = "lllueBridge";
    private static final String PREFS = "lllue_bridge";
    private static final String PREF_KEEP_AWAKE = "keep_awake_when_charging";
    private static final String PREF_STANDBY = "standby_wake_on_command";
    private static final String PREF_IDLE_TIMEOUT_S = "idle_timeout_s";
    public static final int DEFAULT_IDLE_TIMEOUT_S = 30;

    private static volatile boolean running;
    private static volatile boolean wakeLockHeld;
    private static volatile long lastCommandAt;
    private static BridgeService instance;

    private HttpServer server;
    private RuleEngine ruleEngine;
    private PowerManager.WakeLock partialWakeLock;
    private PowerManager.WakeLock screenWakeLock;
    private KeyguardManager.KeyguardLock keyguardLock;
    private boolean keyguardDisabled;
    private boolean receiverRegistered;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable idleReleaseRunnable;
    private Runnable watchdogRunnable;

    private final BroadcastReceiver powerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyKeepAwake();
        }
    };

    public static boolean isRunning() {
        return running;
    }

    public static boolean isWakeLockHeld() {
        return wakeLockHeld;
    }

    public static long getLastCommandAt() {
        return lastCommandAt;
    }

    public static RuleEngine getRuleEngine() {
        BridgeService s = instance;
        return s == null ? null : s.ruleEngine;
    }

    // ---------- settings (SharedPreferences) ----------

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** “插电常亮”开关，默认开启。 */
    public static boolean isKeepAwakeEnabled(Context context) {
        return prefs(context).getBoolean(PREF_KEEP_AWAKE, true);
    }

    public static void setKeepAwakeEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(PREF_KEEP_AWAKE, enabled).apply();
        BridgeService service = instance;
        if (service != null) service.applyKeepAwake();
    }

    /** “息屏待命（指令唤醒）”开关，默认开启。 */
    public static boolean isStandbyEnabled(Context context) {
        return prefs(context).getBoolean(PREF_STANDBY, true);
    }

    public static void setStandbyEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(PREF_STANDBY, enabled).apply();
        BridgeService service = instance;
        if (service != null) service.updateNotification();
    }

    /** 执行完多久无指令就释放屏幕锁恢复息屏（秒）。 */
    public static int getIdleTimeoutS(Context context) {
        int v = prefs(context).getInt(PREF_IDLE_TIMEOUT_S, DEFAULT_IDLE_TIMEOUT_S);
        return Math.max(5, Math.min(v, 3600));
    }

    public static void setIdleTimeoutS(Context context, int seconds) {
        prefs(context).edit()
                .putInt(PREF_IDLE_TIMEOUT_S, Math.max(5, Math.min(seconds, 3600)))
                .apply();
    }

    public static boolean isScreenOn(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    /** 是否插着电（交流/USB/无线充电都算）。 */
    public static boolean isCharging(Context context) {
        Intent battery = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return false;
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (plugged != 0) return true;
        int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
    }

    // ---------- wake-on-command ----------

    /**
     * Called before executing a command (HTTP action or rule). If the screen
     * is off and standby is enabled, wake it and wait briefly for the UI.
     * Safe to call from any thread; the 600ms wait happens on the caller.
     */
    public static void beforeExecution() {
        BridgeService s = instance;
        if (s != null) s.wakeForCommand();
    }

    /** Called after a command finishes; starts/resets the idle screen-off timer. */
    public static void afterExecution() {
        BridgeService s = instance;
        if (s != null) s.scheduleIdleRelease();
    }

    private void wakeForCommand() {
        lastCommandAt = System.currentTimeMillis();
        cancelIdleRelease();
        boolean wasOff = !isScreenOn(this);
        if (wasOff && !isStandbyEnabled(this)) {
            // Standby disabled: do not wake; the command will likely fail,
            // which is the user's explicit choice.
            return;
        }
        acquireScreenWakeLock();
        dismissKeyguardBestEffort();
        if (wasOff) {
            try { Thread.sleep(600); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            dismissKeyguardBestEffort();
        }
        updateNotification();
    }

    private void scheduleIdleRelease() {
        lastCommandAt = System.currentTimeMillis();
        cancelIdleRelease();
        if (isKeepAwakeEnabled(this) && isCharging(this)) {
            // Plugged-in keep-awake wins: never auto-sleep.
            applyKeepAwake();
            return;
        }
        final int timeoutS = getIdleTimeoutS(this);
        idleReleaseRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (BridgeService.this) {
                    if (isKeepAwakeEnabled(BridgeService.this)
                            && isCharging(BridgeService.this)) {
                        applyKeepAwake();
                        return;
                    }
                    releaseScreenWakeLock();
                    updateNotification();
                    Log.i(TAG, "idle timeout, screen lock released");
                }
            }
        };
        handler.postDelayed(idleReleaseRunnable, timeoutS * 1000L);
    }

    private void cancelIdleRelease() {
        if (idleReleaseRunnable != null) {
            handler.removeCallbacks(idleReleaseRunnable);
            idleReleaseRunnable = null;
        }
    }

    // ---------- lifecycle ----------

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        startForeground(1, buildNotification());
        ensureServer();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && partialWakeLock == null) {
            // Keeps CPU + HTTP server reachable while the screen is off
            // (息屏待命). Doze may still delay network on some OEM builds;
            // ignoring battery optimizations is required (MainActivity step 2).
            partialWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lllueBridge:server");
            partialWakeLock.setReferenceCounted(false);
            partialWakeLock.acquire();
        }
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            filter.addAction(Intent.ACTION_BATTERY_CHANGED);
            registerReceiver(powerReceiver, filter);
            receiverRegistered = true;
        }
        applyKeepAwake();
        startWatchdog();
        return START_STICKY;
    }

    private synchronized void ensureServer() {
        if (server == null) server = new HttpServer(this);
        if (ruleEngine == null) {
            ruleEngine = new RuleEngine(this, new RuleEngine.ActionRunner() {
                @Override
                public JSONObject run(JSONArray actions) {
                    BridgeAccessibilityService a11y =
                            BridgeAccessibilityService.getInstance();
                    if (a11y == null) return null;
                    return server.runBatchActions(a11y, actions, false);
                }
            });
        }
        if (!server.isAlive()) {
            try {
                server.start();
                running = true;
                Log.i(TAG, "http server started on port " + HttpServer.PORT);
            } catch (Exception e) {
                running = false;
                Log.w(TAG, "http server start failed");
            }
        } else {
            running = true;
        }
    }

    /** Watchdog: every 30s verify HTTP listener; restart it if it died. */
    private void startWatchdog() {
        if (watchdogRunnable != null) return;
        watchdogRunnable = new Runnable() {
            @Override
            public void run() {
                try {
                    if (server == null || !server.isAlive()) {
                        Log.w(TAG, "watchdog: http listener down, restarting");
                        if (server != null) server.stop();
                        server = new HttpServer(BridgeService.this);
                        ensureServer();
                    }
                    if (BridgeAccessibilityService.getInstance() == null) {
                        Log.w(TAG, "watchdog: accessibility service not connected");
                    }
                } catch (Exception ignored) {
                }
                handler.postDelayed(this, 30000);
            }
        };
        handler.postDelayed(watchdogRunnable, 30000);
    }

    /**
     * 插电 + 开关开 → 拿屏幕唤醒锁保持常亮（暗屏锁，亮度低、防烧屏），
     * 并尽力解除非安全锁屏；拔电或关开关 → 释放（除非刚执行完指令、
     * 空闲计时未到，此时由 scheduleIdleRelease 负责释放）。
     */
    private synchronized void applyKeepAwake() {
        boolean wantAwake = running && isKeepAwakeEnabled(this) && isCharging(this);
        if (wantAwake) {
            cancelIdleRelease();
            acquireScreenWakeLock();
            dismissKeyguardBestEffort();
        } else if (idleReleaseRunnable == null) {
            releaseScreenWakeLock();
        }
        updateNotification();
    }

    private synchronized void acquireScreenWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        if (screenWakeLock == null) {
            // SCREEN_DIM_WAKE_LOCK 已被标记 deprecated，但仍是保持屏幕不息屏的
            // 可用方式；ACQUIRE_CAUSES_WAKEUP 让息屏状态下也能把屏幕唤醒。
            screenWakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "lllueBridge:screen");
            screenWakeLock.setReferenceCounted(false);
        }
        if (!screenWakeLock.isHeld()) screenWakeLock.acquire();
        wakeLockHeld = screenWakeLock.isHeld();
    }

    private synchronized void releaseScreenWakeLock() {
        if (screenWakeLock != null && screenWakeLock.isHeld()) {
            screenWakeLock.release();
        }
        wakeLockHeld = false;
        if (keyguardDisabled && keyguardLock != null) {
            try {
                keyguardLock.reenableKeyguard();
            } catch (Exception ignored) {
            }
            keyguardDisabled = false;
        }
    }

    /** 尽力解除非安全锁屏；设了锁屏密码/图案时无效，仍需用户取消锁屏密码。 */
    private void dismissKeyguardBestEffort() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km == null || !km.isKeyguardLocked() || km.isKeyguardSecure()) return;
            if (keyguardLock == null) {
                keyguardLock = km.newKeyguardLock("lllueBridge");
            }
            keyguardLock.disableKeyguard();
            keyguardDisabled = true;
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        cancelIdleRelease();
        if (watchdogRunnable != null) {
            handler.removeCallbacks(watchdogRunnable);
            watchdogRunnable = null;
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(powerReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        releaseScreenWakeLock();
        if (server != null) server.stop();
        if (partialWakeLock != null && partialWakeLock.isHeld()) partialWakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && running) nm.notify(1, buildNotification());
    }

    private Notification buildNotification() {
        String channelId = "lllue_bridge";
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    channelId, "lllueBridge 服务", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE);
        String text;
        if (wakeLockHeld && isKeepAwakeEnabled(this) && isCharging(this)) {
            text = "插电常亮中，不会息屏（端口 " + HttpServer.PORT + "）";
        } else if (isStandbyEnabled(this)) {
            text = "息屏待命中，指令到达自动亮屏执行（端口 " + HttpServer.PORT + "）";
        } else {
            text = "等待 Muse 通过私人网络连接（端口 " + HttpServer.PORT + "）";
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        return builder
                .setContentTitle("lllueBridge 2.0 正在运行")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
