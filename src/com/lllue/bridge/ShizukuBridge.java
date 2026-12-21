package com.lllue.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Optional Shizuku enhancement. Everything here is best-effort: if Shizuku
 * is not running or not authorized, callers fall back to the accessibility
 * path and all base features keep working.
 */
public final class ShizukuBridge {
    private static final String TAG = "lllueBridge";
    private static volatile IShellService shellService;
    private static volatile boolean binding;

    private ShizukuBridge() {}

    public static boolean isAvailable() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isAuthorized() {
        try {
            return isAvailable()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    /** "not_running" | "not_authorized" | "authorized" */
    public static String state() {
        if (!isAvailable()) return "not_running";
        return isAuthorized() ? "authorized" : "not_authorized";
    }

    public static void requestPermission(int requestCode) {
        try {
            if (isAvailable() && !isAuthorized()) {
                Shizuku.requestPermission(requestCode);
            }
        } catch (Throwable e) {
            Log.w(TAG, "shizuku requestPermission failed");
        }
    }

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            shellService = IShellService.Stub.asInterface(binder);
            binding = false;
            Log.i(TAG, "shizuku shell service connected");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shellService = null;
            binding = false;
            Log.w(TAG, "shizuku shell service disconnected");
        }
    };

    /** Bind (once) and wait briefly for the shell UserService. Null if unavailable. */
    public static IShellService shell(Context context) {
        if (!isAuthorized()) return null;
        IShellService existing = shellService;
        if (existing != null) return existing;
        synchronized (ShizukuBridge.class) {
            if (shellService != null) return shellService;
            if (!binding) {
                binding = true;
                try {
                    Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                            new ComponentName(context.getPackageName(),
                                    ShellUserService.class.getName()))
                            .daemon(true)
                            .processNameSuffix("shell")
                            .tag("lllue-shell")
                            .version(4)
                            .debuggable(false);
                    Shizuku.bindUserService(args, CONNECTION);
                } catch (Throwable e) {
                    binding = false;
                    Log.w(TAG, "shizuku bindUserService failed");
                    return null;
                }
            }
        }
        long deadline = System.currentTimeMillis() + 8000;
        while (shellService == null && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return shellService;
    }

    /** Run argv as shell. Returns output (without exit line) or null on failure. */
    public static String exec(Context context, String... cmd) {
        IShellService svc = shell(context);
        if (svc == null) return null;
        try {
            String raw = svc.exec(cmd);
            if (raw == null) return null;
            int nl = raw.indexOf('\n');
            int exit = -1;
            try { exit = Integer.parseInt(raw.substring(0, nl).trim()); }
            catch (Exception ignored) {}
            String out = nl >= 0 ? raw.substring(nl + 1) : "";
            return exit == 0 ? out : null;
        } catch (Throwable e) {
            shellService = null;
            return null;
        }
    }

    /** Like exec but returns output even on non-zero exit (for probing). */
    public static String execRaw(Context context, String... cmd) {
        IShellService svc = shell(context);
        if (svc == null) return null;
        try {
            return svc.exec(cmd);
        } catch (Throwable e) {
            shellService = null;
            return null;
        }
    }

    public static boolean execOk(Context context, String... cmd) {
        return exec(context, cmd) != null;
    }
}
