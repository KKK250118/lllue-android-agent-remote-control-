package com.lllue.bridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class BridgeAccessibilityService extends AccessibilityService {
    private static volatile BridgeAccessibilityService instance;

    public static BridgeAccessibilityService getInstance() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Local rule engine: fire stored rules when trigger text appears.
        // (Throttled inside RuleEngine; no-op when no rules / service down.)
        RuleEngine engine = BridgeService.getRuleEngine();
        if (engine != null) engine.onWindowEvent(this);
    }

    @Override
    public void onInterrupt() {
    }

    // ---------- node tree ----------

    public JSONObject treeJson(int maxNodes) throws JSONException {
        return treeJson(maxNodes, false);
    }

    /** compact=true: only nodes with text/desc, minimal fields (text/desc/cx/cy/clickable). */
    public JSONObject treeJson(int maxNodes, boolean compact) throws JSONException {
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        JSONArray nodes = new JSONArray();
        int[] count = new int[]{0};
        if (root != null) {
            out.put("package", str(root.getPackageName()));
            if (compact) {
                collectCompact(root, nodes, count, maxNodes, 0);
            } else {
                collect(root, nodes, count, maxNodes, 0);
            }
            root.recycle();
        }
        out.put("nodes", nodes);
        out.put("count", nodes.length());
        out.put("truncated", count[0] >= maxNodes);
        if (compact) out.put("compact", true);
        return out;
    }

    /** Compact node list for batch return_tree: text/desc + center coords, capped. */
    public JSONArray compactNodes(int maxNodes) {
        JSONArray nodes = new JSONArray();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            int[] count = new int[]{0};
            try {
                collectCompact(root, nodes, count, maxNodes, 0);
            } catch (JSONException ignored) {
            }
            root.recycle();
        }
        return nodes;
    }

    private void collectCompact(AccessibilityNodeInfo node, JSONArray nodes, int[] count,
                                int maxNodes, int depth) throws JSONException {
        if (node == null || count[0] >= maxNodes || depth > 40) return;
        String text = str(node.getText());
        String desc = str(node.getContentDescription());
        if (!text.isEmpty() || !desc.isEmpty()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                JSONObject o = new JSONObject();
                if (!text.isEmpty()) o.put("text", trunc(text, 80));
                if (!desc.isEmpty()) o.put("desc", trunc(desc, 80));
                o.put("cx", r.centerX());
                o.put("cy", r.centerY());
                if (node.isClickable()) o.put("clickable", true);
                if (node.isEditable()) o.put("editable", true);
                nodes.put(o);
                count[0]++;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectCompact(child, nodes, count, maxNodes, depth + 1);
                child.recycle();
            }
            if (count[0] >= maxNodes) break;
        }
    }

    private static String trunc(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** First visible text/desc strings (deduped), for tap_text failure diagnostics. */
    public JSONArray visibleTexts(int limit) {
        JSONArray out = new JSONArray();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<String>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            collectVisible(root, seen, limit, 0);
            root.recycle();
        }
        for (String s : seen) out.put(s);
        return out;
    }

    private void collectVisible(AccessibilityNodeInfo node,
                                java.util.LinkedHashSet<String> seen, int limit, int depth) {
        if (node == null || depth > 40 || seen.size() >= limit) return;
        String text = str(node.getText()).trim();
        String desc = str(node.getContentDescription()).trim();
        if (!text.isEmpty()) seen.add(trunc(text, 60));
        if (seen.size() < limit && !desc.isEmpty()) seen.add(trunc(desc, 60));
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectVisible(child, seen, limit, depth + 1);
                child.recycle();
            }
            if (seen.size() >= limit) break;
        }
    }

    private void collect(AccessibilityNodeInfo node, JSONArray nodes, int[] count,
                         int maxNodes, int depth) throws JSONException {
        if (node == null || count[0] >= maxNodes || depth > 40) return;
        String text = str(node.getText());
        String desc = str(node.getContentDescription());
        boolean interesting = !text.isEmpty() || !desc.isEmpty()
                || node.isClickable() || node.isEditable() || node.isFocused();
        if (interesting) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            JSONObject o = new JSONObject();
            if (!text.isEmpty()) o.put("text", text);
            if (!desc.isEmpty()) o.put("desc", desc);
            o.put("class", str(node.getClassName()));
            String viewId = node.getViewIdResourceName();
            if (viewId != null) o.put("id", viewId);
            JSONArray b = new JSONArray();
            b.put(r.left); b.put(r.top); b.put(r.right); b.put(r.bottom);
            o.put("bounds", b);
            o.put("clickable", node.isClickable());
            o.put("editable", node.isEditable());
            o.put("focused", node.isFocused());
            o.put("enabled", node.isEnabled());
            nodes.put(o);
            count[0]++;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collect(child, nodes, count, maxNodes, depth + 1);
                child.recycle();
            }
            if (count[0] >= maxNodes) break;
        }
    }

    public boolean findText(String needle) {
        if (needle == null || needle.isEmpty()) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            String n = needle.toLowerCase(Locale.ROOT);
            return findTextRec(root, n, 0);
        } finally {
            root.recycle();
        }
    }

    private boolean findTextRec(AccessibilityNodeInfo node, String needle, int depth) {
        if (node == null || depth > 40) return false;
        String text = str(node.getText()).toLowerCase(Locale.ROOT);
        String desc = str(node.getContentDescription()).toLowerCase(Locale.ROOT);
        if (text.contains(needle) || desc.contains(needle)) return true;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean hit = findTextRec(child, needle, depth + 1);
                child.recycle();
                if (hit) return true;
            }
        }
        return false;
    }

    /**
     * Poll locally for a node whose text/desc contains needle, then tap its center.
     * Prefers clickable nodes (or a clickable ancestor's bounds); falls back to any
     * matching node's center. Returns result JSON; on failure includes visible texts.
     */
    public JSONObject tapText(String needle, long timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            if (needle == null || needle.isEmpty()) {
                out.put("ok", false);
                out.put("detail", "tap_text empty needle");
                return out;
            }
            String n = needle.toLowerCase(Locale.ROOT);
            long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
            while (true) {
                Rect hit = findTapTarget(n);
                if (hit != null) {
                    boolean ok = tap(hit.centerX(), hit.centerY());
                    out.put("ok", ok);
                    out.put("detail", ok ? "tap_text" : "tap_text gesture failed");
                    out.put("matched", needle);
                    out.put("x", hit.centerX());
                    out.put("y", hit.centerY());
                    return out;
                }
                if (System.currentTimeMillis() >= deadline) break;
                Thread.sleep(120);
            }
            out.put("ok", false);
            out.put("detail", "tap_text not found: " + needle);
            out.put("visible_texts", visibleTexts(30));
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("detail", "tap_text failed");
            } catch (JSONException ignored) {}
            return out;
        }
    }

    private Rect findTapTarget(String needleLower) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        try {
            Rect[] clickableHit = new Rect[1];
            Rect[] anyHit = new Rect[1];
            findTapRec(root, needleLower, 0, clickableHit, anyHit);
            return clickableHit[0] != null ? clickableHit[0] : anyHit[0];
        } finally {
            root.recycle();
        }
    }

    private void findTapRec(AccessibilityNodeInfo node, String needle, int depth,
                            Rect[] clickableHit, Rect[] anyHit) {
        if (node == null || depth > 40 || clickableHit[0] != null) return;
        String text = str(node.getText()).toLowerCase(Locale.ROOT);
        String desc = str(node.getContentDescription()).toLowerCase(Locale.ROOT);
        if (text.contains(needle) || desc.contains(needle)) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                if (node.isClickable()) {
                    clickableHit[0] = r;
                    return;
                }
                // Climb to a clickable ancestor and tap its center instead.
                AccessibilityNodeInfo parent = node.getParent();
                int hops = 0;
                while (parent != null && hops < 6) {
                    if (parent.isClickable()) {
                        Rect pr = new Rect();
                        parent.getBoundsInScreen(pr);
                        if (pr.width() > 0 && pr.height() > 0) clickableHit[0] = pr;
                        parent.recycle();
                        if (clickableHit[0] != null) return;
                        break;
                    }
                    AccessibilityNodeInfo next = parent.getParent();
                    parent.recycle();
                    parent = next;
                    hops++;
                }
                if (anyHit[0] == null) anyHit[0] = r;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                findTapRec(child, needle, depth + 1, clickableHit, anyHit);
                child.recycle();
            }
            if (clickableHit[0] != null) break;
        }
    }

    // ---------- gestures ----------

    public boolean tap(float x, float y) {
        return gesture(x, y, x, y, 60);
    }

    public boolean longPress(float x, float y, long ms) {
        return gesture(x, y, x, y, Math.max(200, ms));
    }

    public boolean swipe(float x1, float y1, float x2, float y2, long ms) {
        return gesture(x1, y1, x2, y2, Math.max(50, ms));
    }

    private boolean gesture(float x1, float y1, float x2, float y2, long durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) path.lineTo(x2, y2);
        GestureDescription desc = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        boolean dispatched = dispatchGesture(desc, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                ok.set(true);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription g) {
                latch.countDown();
            }
        }, null);
        if (!dispatched) return false;
        try {
            latch.await(durationMs + 3000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return ok.get();
    }

    // ---------- keys / text ----------

    public boolean globalKey(String name) {
        if ("back".equals(name)) return performGlobalAction(GLOBAL_ACTION_BACK);
        if ("home".equals(name)) return performGlobalAction(GLOBAL_ACTION_HOME);
        if ("recents".equals(name)) return performGlobalAction(GLOBAL_ACTION_RECENTS);
        return false;
    }

    public boolean setText(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focus == null) focus = findEditable(root, 0);
            if (focus == null) return false;
            try {
                Bundle args = new Bundle();
                args.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                if (focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true;
                }
                // Fallback: clipboard + paste.
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("lllue", text));
                    return focus.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                }
                return false;
            } finally {
                focus.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isEditable() && node.isFocused()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo hit = findEditable(child, depth + 1);
                child.recycle();
                if (hit != null) return hit;
            }
        }
        return null;
    }

    // ---------- screenshot ----------

    private static final java.util.concurrent.ExecutorService SCREENSHOT_EXECUTOR =
            Executors.newSingleThreadExecutor();

    /** Screenshot result with original screen size and returned image size. */
    public static class Shot {
        public byte[] bytes;
        public int screenWidth;
        public int screenHeight;
        public int imageWidth;
        public int imageHeight;
        public String contentType;
    }

    private static final int SMALL_WIDTH = 900;
    private static final int JPEG_QUALITY = 70;

    /**
     * full=false (default, fast): scaled to 900px wide JPEG q70.
     * Coordinate conversion: original = small * (screenWidth / imageWidth).
     * full=true: original-size PNG. Returns null on failure (e.g. secure window).
     */
    public Shot screenshot(final boolean full) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Shot> result = new AtomicReference<Shot>(null);
        takeScreenshot(Display.DEFAULT_DISPLAY, SCREENSHOT_EXECUTOR,
                new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult screenshot) {
                        try {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(
                                    screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                            if (hw != null) {
                                Bitmap bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                                hw.recycle();
                                if (bmp != null) {
                                    Shot shot = new Shot();
                                    shot.screenWidth = bmp.getWidth();
                                    shot.screenHeight = bmp.getHeight();
                                    Bitmap out = bmp;
                                    if (!full && bmp.getWidth() > SMALL_WIDTH) {
                                        int h = Math.max(1, Math.round(
                                                bmp.getHeight() * (float) SMALL_WIDTH
                                                        / bmp.getWidth()));
                                        out = Bitmap.createScaledBitmap(
                                                bmp, SMALL_WIDTH, h, true);
                                    }
                                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                    if (full) {
                                        out.compress(Bitmap.CompressFormat.PNG, 100, bos);
                                        shot.contentType = "image/png";
                                    } else {
                                        out.compress(Bitmap.CompressFormat.JPEG,
                                                JPEG_QUALITY, bos);
                                        shot.contentType = "image/jpeg";
                                    }
                                    shot.imageWidth = out.getWidth();
                                    shot.imageHeight = out.getHeight();
                                    shot.bytes = bos.toByteArray();
                                    if (out != bmp) out.recycle();
                                    bmp.recycle();
                                    result.set(shot);
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            try { screenshot.getHardwareBuffer().close(); } catch (Exception ignored) {}
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        latch.countDown();
                    }
                });
        try {
            latch.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }
}
