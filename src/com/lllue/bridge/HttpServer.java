package com.lllue.bridge;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal hand-rolled HTTP server. Every request needs the bearer token. */
public class HttpServer {
    public static final int PORT = 18766;
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_NODES = 600;

    private final Context context;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService pool;

    public HttpServer(Context context) {
        this.context = context.getApplicationContext();
    }

    public synchronized void start() throws Exception {
        if (running) return;
        serverSocket = new ServerSocket(PORT);
        pool = Executors.newCachedThreadPool();
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket socket = serverSocket.accept();
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                handle(socket);
                            }
                        });
                    } catch (Exception e) {
                        if (running) {
                            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                        }
                    }
                }
            }
        }, "lllue-bridge-http");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    public boolean isRunning() {
        return running;
    }

    /** True only if the accept loop should be able to take connections. */
    public boolean isAlive() {
        return running && serverSocket != null && !serverSocket.isClosed()
                && serverSocket.isBound();
    }

    // ---------- request handling ----------

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            // Read headers as raw bytes so body byte-count stays exact for UTF-8.
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int matched = 0;
            int c;
            while ((c = in.read()) >= 0) {
                headBuf.write(c);
                if ((matched == 0 || matched == 2) && c == '\r') matched++;
                else if ((matched == 1 || matched == 3) && c == '\n') matched++;
                else matched = (c == '\r') ? 1 : 0;
                if (matched == 4) break;
                if (headBuf.size() > 65536) { respond(socket, 400, jsonError("headers too large")); return; }
            }
            String[] lines = new String(headBuf.toByteArray(), StandardCharsets.UTF_8).split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) { socket.close(); return; }
            String[] parts = lines[0].split(" ");
            if (parts.length < 2) { respond(socket, 400, jsonError("bad request")); return; }
            String method = parts[0];
            String path = parts[1];
            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) {
                query = path.substring(q + 1);
                path = path.substring(0, q);
            }

            String auth = null;
            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase();
                String value = lines[i].substring(colon + 1).trim();
                if (name.equals("authorization")) auth = value;
                if (name.equals("content-length")) {
                    try { contentLength = Integer.parseInt(value); } catch (Exception ignored) {}
                }
            }

            if (!authorized(auth)) {
                respond(socket, 401, jsonError("unauthorized"));
                return;
            }

            String body = "";
            if (contentLength > 0) {
                if (contentLength > MAX_BODY) {
                    respond(socket, 413, jsonError("body too large"));
                    return;
                }
                byte[] buf = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = in.read(buf, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            route(socket, method, path, query, body);
        } catch (Exception e) {
            try { respond(socket, 500, jsonError("internal error")); } catch (Exception ignored) {}
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private boolean authorized(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return false;
        String given = auth.substring(7).trim();
        byte[] a = given.getBytes(StandardCharsets.UTF_8);
        byte[] b = BridgeToken.TOKEN.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    private static boolean queryFlag(String query, String name) {
        if (query == null || query.isEmpty()) return false;
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equals(name)) {
                return kv.length < 2 || kv[1].equals("1") || kv[1].equalsIgnoreCase("true");
            }
        }
        return false;
    }

    private void route(Socket socket, String method, String path, String query, String body)
            throws Exception {
        BridgeAccessibilityService a11y = BridgeAccessibilityService.getInstance();

        if (method.equals("GET") && path.equals("/status")) {
            respond(socket, 200, statusJson(a11y).toString());
            return;
        }
        if (method.equals("GET") && path.equals("/settings")) {
            respond(socket, 200, settingsJson().toString());
            return;
        }
        if (method.equals("POST") && path.equals("/settings")) {
            JSONObject req = body.isEmpty() ? new JSONObject() : new JSONObject(body);
            if (req.has("idle_timeout_s")) {
                BridgeService.setIdleTimeoutS(context, req.optInt("idle_timeout_s",
                        BridgeService.DEFAULT_IDLE_TIMEOUT_S));
            }
            if (req.has("standby_enabled")) {
                BridgeService.setStandbyEnabled(context, req.optBoolean("standby_enabled", true));
            }
            if (req.has("keep_awake_enabled")) {
                BridgeService.setKeepAwakeEnabled(context,
                        req.optBoolean("keep_awake_enabled", true));
            }
            respond(socket, 200, settingsJson().toString());
            return;
        }
        // Rule CRUD works even before accessibility is enabled.
        if (path.equals("/rules") || path.startsWith("/rules/")) {
            handleRules(socket, method, path, body);
            return;
        }
        if (path.startsWith("/vdisp/")) {
            handleVdisp(socket, method, path, body);
            return;
        }
        if (a11y == null) {
            respond(socket, 503, jsonError("accessibility service not enabled"));
            return;
        }
        if (method.equals("GET") && path.equals("/tree")) {
            BridgeService.beforeExecution();
            try {
                boolean compact = queryFlag(query, "compact");
                respond(socket, 200, a11y.treeJson(MAX_NODES, compact).toString());
            } finally {
                BridgeService.afterExecution();
            }
            return;
        }
        if (method.equals("GET") && path.equals("/screenshot")) {
            BridgeService.beforeExecution();
            try {
                boolean full = queryFlag(query, "full");
                if (!full && ShizukuBridge.isAuthorized()) {
                    IShellService svc = ShizukuBridge.shell(context);
                    byte[] jpeg = svc == null ? null : svc.screenshotJpeg(900);
                    if (jpeg != null && jpeg.length > 0) {
                        respondBytes(socket, 200, "image/jpeg", jpeg,
                                "X-Source: shizuku-screencap\r\n");
                        return;
                    }
                }
                BridgeAccessibilityService.Shot shot = a11y.screenshot(full);
                if (shot == null || shot.bytes == null) {
                    respond(socket, 500, jsonError("screenshot failed"));
                } else {
                    String extra = "X-Screen-Width: " + shot.screenWidth + "\r\n"
                            + "X-Screen-Height: " + shot.screenHeight + "\r\n"
                            + "X-Image-Width: " + shot.imageWidth + "\r\n"
                            + "X-Image-Height: " + shot.imageHeight + "\r\n";
                    respondBytes(socket, 200, shot.contentType, shot.bytes, extra);
                }
            } finally {
                BridgeService.afterExecution();
            }
            return;
        }
        if (method.equals("POST")) {
            JSONObject req = body.isEmpty() ? new JSONObject() : new JSONObject(body);
            // Execution commands wake the screen first (息屏待命), then the
            // idle timer lets it sleep again. Screen is ON while executing.
            BridgeService.beforeExecution();
            try {
                if (path.equals("/batch")) {
                    respond(socket, 200, runBatch(a11y, req).toString());
                    return;
                }
                String type = path.substring(1);
                JSONObject action = new JSONObject(req.toString());
                action.put("type", type);
                JSONObject result = runAction(a11y, action);
                respond(socket, result.optBoolean("ok") ? 200 : 400, result.toString());
                return;
            } finally {
                BridgeService.afterExecution();
            }
        }
        respond(socket, 404, jsonError("not found"));
    }

    private JSONObject statusJson(BridgeAccessibilityService a11y) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("accessibility", a11y != null);
        o.put("model", Build.MODEL);
        o.put("android", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
            o.put("screen_width", dm.widthPixels);
            o.put("screen_height", dm.heightPixels);
        }
        Intent battery = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level >= 0 && scale > 0) o.put("battery", level * 100 / scale);
        }
        o.put("charging", BridgeService.isCharging(context));
        o.put("keep_awake_enabled", BridgeService.isKeepAwakeEnabled(context));
        o.put("wake_lock_held", BridgeService.isWakeLockHeld());
        o.put("version", "2.0");
        o.put("screen_on", BridgeService.isScreenOn(context));
        o.put("standby_enabled", BridgeService.isStandbyEnabled(context));
        o.put("idle_timeout_s", BridgeService.getIdleTimeoutS(context));
        o.put("last_command_at", BridgeService.getLastCommandAt());
        RuleEngine engine = BridgeService.getRuleEngine();
        o.put("rules", engine == null ? 0 : engine.ruleCount());
        o.put("shizuku_available", ShizukuBridge.isAvailable());
        o.put("shizuku_authorized", ShizukuBridge.isAuthorized());
        o.put("shizuku_state", ShizukuBridge.state());
        return o;
    }

    private JSONObject settingsJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("standby_enabled", BridgeService.isStandbyEnabled(context));
        o.put("keep_awake_enabled", BridgeService.isKeepAwakeEnabled(context));
        o.put("idle_timeout_s", BridgeService.getIdleTimeoutS(context));
        return o;
    }

    // ---------- local rules ----------

    private void handleRules(Socket socket, String method, String path, String body)
            throws Exception {
        RuleEngine engine = BridgeService.getRuleEngine();
        if (engine == null) {
            respond(socket, 503, jsonError("service not running"));
            return;
        }
        if (method.equals("GET") && path.equals("/rules")) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("rules", engine.listRules());
            respond(socket, 200, o.toString());
            return;
        }
        if (method.equals("POST") && path.equals("/rules")) {
            try {
                JSONObject req = body.isEmpty() ? new JSONObject() : new JSONObject(body);
                JSONObject rule = engine.upsertRule(req);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("rule", rule);
                respond(socket, 200, o.toString());
            } catch (IllegalArgumentException e) {
                respond(socket, 400, jsonError(e.getMessage()));
            }
            return;
        }
        if (path.startsWith("/rules/")) {
            String rest = path.substring("/rules/".length());
            boolean toggle = rest.endsWith("/toggle");
            String name = toggle ? rest.substring(0, rest.length() - "/toggle".length()) : rest;
            name = java.net.URLDecoder.decode(name, "UTF-8");
            if (method.equals("DELETE") && !toggle) {
                boolean removed = engine.deleteRule(name);
                JSONObject o = new JSONObject();
                o.put("ok", removed);
                o.put("deleted", name);
                respond(socket, removed ? 200 : 404, o.toString());
                return;
            }
            if (method.equals("POST") && toggle) {
                Boolean enabled = null;
                if (body != null && !body.isEmpty()) {
                    JSONObject req = new JSONObject(body);
                    if (req.has("enabled")) enabled = req.optBoolean("enabled");
                }
                JSONObject rule = engine.toggleRule(name, enabled);
                if (rule == null) {
                    respond(socket, 404, jsonError("rule not found"));
                } else {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("rule", rule);
                    respond(socket, 200, o.toString());
                }
                return;
            }
        }
        respond(socket, 404, jsonError("not found"));
    }

    // ---------- actions ----------

    private JSONObject runBatch(BridgeAccessibilityService a11y, JSONObject req) throws Exception {
        return runBatchActions(a11y, req.optJSONArray("actions"),
                req.optBoolean("return_tree", false),
                req.optBoolean("stop_on_error", true));
    }

    /** Shared batch executor: /batch endpoint and local rule engine. */
    public JSONObject runBatchActions(BridgeAccessibilityService a11y, JSONArray actions,
                                      boolean returnTree) {
        try {
            return runBatchActions(a11y, actions, returnTree, true);
        } catch (Exception e) {
            return result(false, "batch failed");
        }
    }

    private JSONObject runBatchActions(BridgeAccessibilityService a11y, JSONArray actions,
                                       boolean returnTree, boolean stopOnError)
            throws Exception {
        JSONObject out = new JSONObject();
        JSONArray results = new JSONArray();
        boolean allOk = true;
        if (actions != null) {
            for (int i = 0; i < actions.length(); i++) {
                JSONObject action = actions.optJSONObject(i);
                JSONObject r = action == null
                        ? result(false, "bad action") : runAction(a11y, action);
                r.put("index", i);
                results.put(r);
                if (!r.optBoolean("ok")) {
                    allOk = false;
                    if (stopOnError) break;
                }
            }
        }
        out.put("ok", allOk);
        out.put("results", results);
        if (returnTree) {
            // Let the UI settle briefly, then return a compact node list so the
            // caller can confirm the result without a screenshot round-trip.
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            out.put("tree", a11y.compactNodes(80));
        }
        return out;
    }

    private JSONObject runAction(BridgeAccessibilityService a11y, JSONObject a) {
        String type = a.optString("type", "");
        try {
            if (type.equals("tap")) {
                int x = (int) Math.round(a.getDouble("x"));
                int y = (int) Math.round(a.getDouble("y"));
                if (shellInput("tap", x, y)) return result(true, "tap via shizuku");
                return result(a11y.tap(x, y), "tap");
            }
            if (type.equals("longpress")) {
                return result(a11y.longPress((float) a.getDouble("x"), (float) a.getDouble("y"),
                        a.optLong("ms", 600)), "longpress");
            }
            if (type.equals("swipe")) {
                int x1 = (int) Math.round(a.getDouble("x1"));
                int y1 = (int) Math.round(a.getDouble("y1"));
                int x2 = (int) Math.round(a.getDouble("x2"));
                int y2 = (int) Math.round(a.getDouble("y2"));
                long ms = a.optLong("ms", 300);
                if (ShizukuBridge.isAuthorized() && ShizukuBridge.execOk(context,
                        "input", "swipe", String.valueOf(x1), String.valueOf(y1),
                        String.valueOf(x2), String.valueOf(y2), String.valueOf(ms))) {
                    return result(true, "swipe via shizuku");
                }
                return result(a11y.swipe(x1, y1, x2, y2, ms), "swipe");
            }
            if (type.equals("key")) {
                String name = a.optString("name", "");
                String code = "back".equals(name) ? "4"
                        : "home".equals(name) ? "3"
                        : "recents".equals(name) ? "187" : null;
                if (code != null && ShizukuBridge.isAuthorized()
                        && ShizukuBridge.execOk(context, "input", "keyevent", code)) {
                    return result(true, "key via shizuku");
                }
                return result(a11y.globalKey(name), "key");
            }
            if (type.equals("text")) {
                return result(a11y.setText(a.optString("text", "")), "text");
            }
            if (type.equals("launch")) {
                return result(launch(a.optString("package", "")), "launch");
            }
            if (type.equals("wait")) {
                Thread.sleep(Math.min(a.optLong("ms", 500), 30000));
                return result(true, "wait");
            }
            if (type.equals("tap_text") || type.equals("tap_desc")) {
                String needle = a.optString("text", "");
                if (needle.isEmpty()) needle = a.optString("desc", "");
                long timeout = Math.min(a.optLong("timeout_ms", 8000), 60000);
                return a11y.tapText(needle, timeout);
            }
            if (type.equals("wait_text")) {
                String text = a.optString("text", "");
                long timeout = Math.min(a.optLong("timeout_ms", 10000), 60000);
                long deadline = System.currentTimeMillis() + timeout;
                while (System.currentTimeMillis() < deadline) {
                    if (a11y.findText(text)) return result(true, "wait_text found");
                    Thread.sleep(120);
                }
                return result(false, "wait_text timeout");
            }
            return result(false, "unknown action: " + type);
        } catch (Exception e) {
            return result(false, type + " failed");
        }
    }

    private boolean shellInput(String kind, int x, int y) {
        return ShizukuBridge.isAuthorized() && ShizukuBridge.execOk(context,
                "input", kind, String.valueOf(x), String.valueOf(y));
    }

    private boolean launch(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (ShizukuBridge.isAuthorized()) {
            String comp = resolveLauncher(pkg);
            if (comp != null && ShizukuBridge.execOk(context,
                    "am", "start", "-n", comp)) {
                return true;
            }
        }
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        return true;
    }

    private JSONObject result(boolean ok, String detail) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok);
            o.put("detail", detail);
        } catch (Exception ignored) {}
        return o;
    }

    private String resolveLauncher(String pkg) {
        String out = ShizukuBridge.exec(context, "cmd", "package", "resolve-activity",
                "--brief", "-c", "android.intent.category.LAUNCHER", pkg);
        if (out == null) return null;
        String[] lines = out.trim().split("\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.contains("/")) return line;
        }
        return null;
    }

    /**
     * Experimental virtual display (Shizuku shell). Does NOT wake the main
     * screen. Unverified on the target tablet; failures return ok:false
     * with detail and never affect the main path.
     */
    private void handleVdisp(Socket socket, String method, String path, String body)
            throws Exception {
        if (!ShizukuBridge.isAuthorized()) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "shizuku not authorized");
            o.put("shizuku_state", ShizukuBridge.state());
            respond(socket, 503, o.toString());
            return;
        }
        IShellService svc = ShizukuBridge.shell(context);
        if (svc == null) {
            respond(socket, 503, jsonError("shizuku shell service unavailable"));
            return;
        }
        JSONObject req = (body == null || body.isEmpty())
                ? new JSONObject() : new JSONObject(body);
        if (method.equals("GET") && path.equals("/vdisp/probe")) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("experimental", true);
            o.put("display_id", svc.vdispId());
            o.put("cmd_display_help", trunc(
                    ShizukuBridge.execRaw(context, "cmd", "display", "help"), 4000));
            o.put("cmd_display_get_displays", trunc(
                    ShizukuBridge.execRaw(context, "cmd", "display", "get-displays"), 4000));
            respond(socket, 200, o.toString());
            return;
        }
        if (method.equals("POST") && path.equals("/vdisp/create")) {
            int w = req.optInt("width", 1600);
            int h = req.optInt("height", 2560);
            int dpi = req.optInt("dpi", 320);
            int id = svc.vdispCreate(w, h, dpi);
            JSONObject o = new JSONObject();
            o.put("ok", id >= 0);
            o.put("experimental", true);
            o.put("display_id", id);
            o.put("width", w);
            o.put("height", h);
            if (id < 0) o.put("detail", "virtual display creation failed on this device");
            respond(socket, id >= 0 ? 200 : 500, o.toString());
            return;
        }
        if (method.equals("POST") && path.equals("/vdisp/launch")) {
            int id = svc.vdispId();
            String pkg = req.optString("package", "");
            JSONObject o = new JSONObject();
            o.put("experimental", true);
            o.put("display_id", id);
            if (id < 0) {
                o.put("ok", false);
                o.put("detail", "no virtual display; POST /vdisp/create first");
                respond(socket, 400, o.toString());
                return;
            }
            String comp = resolveLauncher(pkg);
            boolean ok = comp != null && ShizukuBridge.execOk(context,
                    "am", "start", "--display", String.valueOf(id), "-n", comp);
            o.put("ok", ok);
            o.put("component", comp == null ? JSONObject.NULL : comp);
            respond(socket, ok ? 200 : 500, o.toString());
            return;
        }
        if (method.equals("GET") && path.equals("/vdisp/screenshot")) {
            byte[] jpeg = svc.vdispScreenshotJpeg(900);
            if (jpeg == null || jpeg.length == 0) {
                respond(socket, 500, jsonError("vdisp screenshot failed"));
            } else {
                respondBytes(socket, 200, "image/jpeg", jpeg,
                        "X-Source: vdisp-experimental\r\n");
            }
            return;
        }
        if (method.equals("POST") && (path.equals("/vdisp/tap")
                || path.equals("/vdisp/swipe") || path.equals("/vdisp/key"))) {
            int id = svc.vdispId();
            JSONObject o = new JSONObject();
            o.put("experimental", true);
            o.put("display_id", id);
            if (id < 0) {
                o.put("ok", false);
                o.put("detail", "no virtual display");
                respond(socket, 400, o.toString());
                return;
            }
            boolean ok;
            if (path.equals("/vdisp/tap")) {
                ok = ShizukuBridge.execOk(context, "input", "-d", String.valueOf(id),
                        "tap", String.valueOf((int) Math.round(req.optDouble("x", 0))),
                        String.valueOf((int) Math.round(req.optDouble("y", 0))));
            } else if (path.equals("/vdisp/swipe")) {
                ok = ShizukuBridge.execOk(context, "input", "-d", String.valueOf(id),
                        "swipe",
                        String.valueOf((int) Math.round(req.optDouble("x1", 0))),
                        String.valueOf((int) Math.round(req.optDouble("y1", 0))),
                        String.valueOf((int) Math.round(req.optDouble("x2", 0))),
                        String.valueOf((int) Math.round(req.optDouble("y2", 0))),
                        String.valueOf(req.optLong("ms", 300)));
            } else {
                String name = req.optString("name", "");
                String code = "back".equals(name) ? "4"
                        : "home".equals(name) ? "3"
                        : "recents".equals(name) ? "187" : name;
                ok = ShizukuBridge.execOk(context, "input", "-d", String.valueOf(id),
                        "keyevent", code);
            }
            o.put("ok", ok);
            respond(socket, ok ? 200 : 500, o.toString());
            return;
        }
        if (method.equals("POST") && path.equals("/vdisp/destroy")) {
            svc.vdispDestroy();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("experimental", true);
            respond(socket, 200, o.toString());
            return;
        }
        respond(socket, 404, jsonError("not found"));
    }

    private static String trunc(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ---------- responses ----------

    private String jsonError(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) {}
        return o.toString();
    }

    private void respond(Socket socket, int code, String json) throws Exception {
        respondBytes(socket, code, "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8));
    }

    private void respondBytes(Socket socket, int code, String contentType, byte[] body)
            throws Exception {
        respondBytes(socket, code, contentType, body, "");
    }

    private void respondBytes(Socket socket, int code, String contentType, byte[] body,
                              String extraHeaders) throws Exception {
        String reason = code == 200 ? "OK" : code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized" : code == 404 ? "Not Found"
                : code == 413 ? "Payload Too Large" : code == 503 ? "Service Unavailable"
                : "Internal Server Error";
        OutputStream out = socket.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + extraHeaders
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }
}
