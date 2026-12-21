package com.lllue.bridge;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private TextView statusView;
    private Switch keepAwakeSwitch;
    private Switch standbySwitch;

    private final BroadcastReceiver powerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("lllueBridge 2.0");
        title.setTextSize(26);
        layout.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(16);
        layout.addView(statusView);

        layout.addView(button("1. 打开无障碍设置（开启 lllueBridge）", new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        }));
        layout.addView(button("2. 申请忽略电池优化", new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            }
        }));
        layout.addView(button("3. 启动服务", new View.OnClickListener() {
            @Override public void onClick(View v) {
                startForegroundService(new Intent(MainActivity.this, BridgeService.class));
                refreshDelayed();
            }
        }));
        layout.addView(button("4. 请求 Shizuku 授权（可选增强）", new View.OnClickListener() {
            @Override public void onClick(View v) {
                ShizukuBridge.requestPermission(1001);
                refreshDelayed();
            }
        }));
        layout.addView(button("停止服务", new View.OnClickListener() {
            @Override public void onClick(View v) {
                stopService(new Intent(MainActivity.this, BridgeService.class));
                refreshDelayed();
            }
        }));
        layout.addView(button("刷新状态", new View.OnClickListener() {
            @Override public void onClick(View v) { refresh(); }
        }));

        keepAwakeSwitch = new Switch(this);
        keepAwakeSwitch.setText("插电常亮（插着电时屏幕不息屏，拔电恢复正常）");
        keepAwakeSwitch.setTextSize(16);
        keepAwakeSwitch.setChecked(BridgeService.isKeepAwakeEnabled(this));
        keepAwakeSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                BridgeService.setKeepAwakeEnabled(MainActivity.this, isChecked);
                refreshDelayed();
            }
        });
        layout.addView(keepAwakeSwitch);

        standbySwitch = new Switch(this);
        standbySwitch.setText("息屏待命（息屏时指令到达自动亮屏执行，执行完自动息屏）");
        standbySwitch.setTextSize(16);
        standbySwitch.setChecked(BridgeService.isStandbyEnabled(this));
        standbySwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                BridgeService.setStandbyEnabled(MainActivity.this, isChecked);
                refreshDelayed();
            }
        });
        layout.addView(standbySwitch);

        TextView hint = new TextView(this);
        hint.setText("\n使用顺序：先装 Tailscale 并登录同一账号保持连接，"
                + "再开启无障碍，最后启动服务。把下面 100 开头的 IP 发给 Muse 即可。\n"
                + "OPPO 平板还需在设置里把本应用和 Tailscale 都设为允许自启动、允许后台运行。\n"
                + "息屏说明：执行指令时屏幕会亮，执行完自动息屏，不是全程黑屏；"
                + "有锁屏密码时解不开，请取消锁屏密码。重启后服务自动启动，"
                + "但无障碍需确认仍开启，Tailscale 需设自启动。");
        hint.setTextSize(14);
        layout.addView(hint);

        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(
                    new rikka.shizuku.Shizuku.OnRequestPermissionResultListener() {
                        @Override
                        public void onRequestPermissionResult(int requestCode, int grantResult) {
                            refreshDelayed();
                        }
                    });
            rikka.shizuku.Shizuku.addBinderReceivedListener(
                    new rikka.shizuku.Shizuku.OnBinderReceivedListener() {
                        @Override public void onBinderReceived() { refreshDelayed(); }
                    });
        } catch (Throwable ignored) {
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        registerReceiver(powerReceiver, filter);
        // 插电常亮开着时，尽量解除非安全锁屏（有锁屏密码时无效）。
        if (BridgeService.isKeepAwakeEnabled(this) && BridgeService.isCharging(this)) {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked() && !km.isKeyguardSecure()) {
                km.requestDismissKeyguard(this, null);
            }
        }
        refresh();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(powerReceiver);
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(listener);
        return b;
    }

    private void refreshDelayed() {
        statusView.postDelayed(new Runnable() {
            @Override public void run() { refresh(); }
        }, 600);
    }

    private void refresh() {
        boolean a11y = BridgeAccessibilityService.getInstance() != null;
        boolean service = BridgeService.isRunning();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        StringBuilder sb = new StringBuilder();
        sb.append("\n无障碍：").append(a11y ? "已开启 ✓" : "未开启 ✗");
        sb.append("\n服务：").append(service ? "运行中 ✓（端口 " + HttpServer.PORT + "）" : "未启动 ✗");
        sb.append("\n忽略电池优化：").append(batteryOk ? "已允许 ✓" : "未允许 ✗");
        boolean charging = BridgeService.isCharging(this);
        boolean keepAwake = BridgeService.isKeepAwakeEnabled(this);
        sb.append("\n充电：").append(charging ? "插电中 ✓" : "未插电");
        sb.append("\n插电常亮：").append(keepAwake ? "开" : "关");
        if (keepAwake) {
            sb.append(BridgeService.isWakeLockHeld()
                    ? "（当前常亮中，不会息屏）"
                    : (service ? "（插电后自动常亮）" : "（服务启动且插电后常亮）"));
        }
        if (keepAwakeSwitch != null && keepAwakeSwitch.isChecked() != keepAwake) {
            keepAwakeSwitch.setChecked(keepAwake);
        }
        boolean standby = BridgeService.isStandbyEnabled(this);
        sb.append("\n息屏待命：").append(standby
                ? "开（指令唤醒，空闲 " + BridgeService.getIdleTimeoutS(this) + " 秒后自动息屏）"
                : "关");
        if (standbySwitch != null && standbySwitch.isChecked() != standby) {
            standbySwitch.setChecked(standby);
        }
        RuleEngine engine = BridgeService.getRuleEngine();
        sb.append("\n本地规则：").append(engine == null ? "服务未启动" : engine.ruleCount() + " 条");
        sb.append("\n屏幕：").append(BridgeService.isScreenOn(this) ? "亮着" : "息屏");
        String shizuku = ShizukuBridge.state();
        sb.append("\nShizuku：").append(
                "authorized".equals(shizuku) ? "已授权 ✓（shell 增强可用）"
                : "not_authorized".equals(shizuku) ? "运行中未授权（点按钮 4 授权）"
                : "未运行（先在 Shizuku 里启动服务）");
        sb.append("\n\n本机 IP（100 开头的是 Tailscale 地址）：\n");
        sb.append(localIps());
        sb.append("\n");
        statusView.setText(sb.toString());
    }

    private String localIps() {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        sb.append(addr.getHostAddress())
                          .append("  (").append(iface.getName()).append(")\n");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return sb.length() == 0 ? "（暂无，检查 Wi-Fi / Tailscale 是否连接）\n" : sb.toString();
    }
}
