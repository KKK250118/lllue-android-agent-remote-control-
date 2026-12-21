package com.lllue.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Start the foreground service after reboot. Accessibility still has to be
 * enabled by the user in system settings (Android does not allow apps to
 * enable it themselves), and Tailscale needs its own auto-start setting.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            try {
                Intent service = new Intent(context, BridgeService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(service);
                } else {
                    context.startService(service);
                }
                Log.i("lllueBridge", "service started after boot");
            } catch (Exception e) {
                Log.w("lllueBridge", "boot start failed");
            }
        }
    }
}
