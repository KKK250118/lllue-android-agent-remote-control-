package com.lllue.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local rule engine: rules live on the tablet and fire without a cloud
 * round-trip. On accessibility events (throttled), if a rule's trigger_text
 * is present in the current window and its cooldown has passed, its batch
 * actions run locally (same executor as /batch, incl. tap_text/wait_text).
 *
 * Honest limits: while the screen is off there are no window events, so a
 * rule cannot fire from a black screen by itself; it fires when the UI is
 * awake/changing (including right after a wake-on-command). Firing goes
 * through the same wake logic, so the screen is on while actions run.
 */
public class RuleEngine {
    private static final String TAG = "lllueBridge";
    private static final String PREFS = "lllue_bridge_rules";
    private static final String KEY_RULES = "rules_json";
    public static final long DEFAULT_COOLDOWN_MS = 10000;

    public interface ActionRunner {
        /** Run batch actions; return result JSON or null if unavailable. */
        JSONObject run(JSONArray actions);
    }

    private final Context context;
    private final ActionRunner runner;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Set<String> runningRules = new HashSet<String>();
    private volatile long lastCheckAt;

    public RuleEngine(Context context, ActionRunner runner) {
        this.context = context.getApplicationContext();
        this.runner = runner;
    }

    // ---------- persistence ----------

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized JSONArray listRules() {
        try {
            String raw = prefs().getString(KEY_RULES, "[]");
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private synchronized void saveRules(JSONArray rules) {
        prefs().edit().putString(KEY_RULES, rules.toString()).apply();
    }

    public int ruleCount() {
        return listRules().length();
    }

    /** Create or replace a rule by name. Returns the stored rule. */
    public synchronized JSONObject upsertRule(JSONObject req) throws Exception {
        String name = req.optString("name", "").trim();
        String trigger = req.optString("trigger_text", "").trim();
        JSONArray actions = req.optJSONArray("actions");
        if (name.isEmpty()) throw new IllegalArgumentException("name required");
        if (trigger.isEmpty()) throw new IllegalArgumentException("trigger_text required");
        if (actions == null || actions.length() == 0) {
            throw new IllegalArgumentException("actions required");
        }
        JSONObject rule = new JSONObject();
        rule.put("name", name);
        rule.put("trigger_text", trigger);
        rule.put("actions", actions);
        rule.put("cooldown_ms", Math.max(1000,
                req.optLong("cooldown_ms", DEFAULT_COOLDOWN_MS)));
        rule.put("enabled", req.optBoolean("enabled", true));
        rule.put("last_fired", 0);

        JSONArray rules = listRules();
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r != null && name.equals(r.optString("name"))) {
                rule.put("last_fired", r.optLong("last_fired", 0));
                out.put(rule);
                replaced = true;
            } else if (r != null) {
                out.put(r);
            }
        }
        if (!replaced) out.put(rule);
        saveRules(out);
        return rule;
    }

    public synchronized boolean deleteRule(String name) {
        JSONArray rules = listRules();
        JSONArray out = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r == null) continue;
            if (name.equals(r.optString("name"))) {
                removed = true;
            } else {
                out.put(r);
            }
        }
        if (removed) saveRules(out);
        return removed;
    }

    /** Toggle enabled (or set explicitly if enabled != null). Returns rule or null. */
    public synchronized JSONObject toggleRule(String name, Boolean enabled) {
        JSONArray rules = listRules();
        JSONObject found = null;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r != null && name.equals(r.optString("name"))) {
                try {
                    boolean next = enabled != null
                            ? enabled.booleanValue() : !r.optBoolean("enabled", true);
                    r.put("enabled", next);
                } catch (Exception ignored) {
                }
                found = r;
            }
        }
        if (found != null) saveRules(rules);
        return found;
    }

    private synchronized void markFired(String name, long at) {
        JSONArray rules = listRules();
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r != null && name.equals(r.optString("name"))) {
                try { r.put("last_fired", at); } catch (Exception ignored) {}
            }
        }
        saveRules(rules);
    }

    // ---------- triggering ----------

    /** Called from the accessibility service on window events (throttled here). */
    public void onWindowEvent(final BridgeAccessibilityService a11y) {
        long now = System.currentTimeMillis();
        if (now - lastCheckAt < 500) return;
        lastCheckAt = now;
        final JSONArray rules = listRules();
        if (rules.length() == 0) return;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                checkAndFire(a11y, rules);
            }
        });
    }

    private void checkAndFire(BridgeAccessibilityService a11y, JSONArray rules) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.optJSONObject(i);
            if (rule == null || !rule.optBoolean("enabled", true)) continue;
            final String name = rule.optString("name", "");
            String trigger = rule.optString("trigger_text", "");
            long cooldown = Math.max(1000,
                    rule.optLong("cooldown_ms", DEFAULT_COOLDOWN_MS));
            if (name.isEmpty() || trigger.isEmpty()) continue;
            synchronized (runningRules) {
                if (runningRules.contains(name)) continue;
            }
            if (now - rule.optLong("last_fired", 0) < cooldown) continue;
            if (!a11y.findText(trigger)) continue;

            synchronized (runningRules) {
                if (!runningRules.add(name)) continue;
            }
            try {
                Log.i(TAG, "rule fired: " + name);
                markFired(name, System.currentTimeMillis());
                BridgeService.beforeExecution();
                try {
                    JSONArray actions = rule.optJSONArray("actions");
                    if (actions != null && runner != null) runner.run(actions);
                } finally {
                    BridgeService.afterExecution();
                }
            } catch (Exception e) {
                Log.w(TAG, "rule execution failed: " + name);
            } finally {
                synchronized (runningRules) {
                    runningRules.remove(name);
                }
            }
        }
    }
}
