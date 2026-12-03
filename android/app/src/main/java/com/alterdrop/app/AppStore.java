package com.alterdrop.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

public class AppStore {
    private static final String PREFS = "alterdrop_store_v1";
    private static final String KEY_DEVICE_ID = "deviceId";
    private static final String KEY_DEVICE_NAME = "deviceName";
    private static final String KEY_AUTO_COPY = "autoCopyText";
    private static final String KEY_AUTO_SYNC_CLIP = "autoSyncClipboard";
    private static final String KEY_SAVE_TREE_URI = "saveTreeUri";
    private static final String KEY_SAVE_DIR_LABEL = "saveDirLabel";
    private static final String KEY_THEME = "theme";
    private static final String KEY_HISTORY = "history";
    private static final int MAX_HISTORY = 250;

    private final SharedPreferences prefs;

    public AppStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.contains(KEY_DEVICE_ID)) {
            String model = (Build.MANUFACTURER != null ? Build.MANUFACTURER + " " : "") + Build.MODEL;
            prefs.edit()
                    .putString(KEY_DEVICE_ID, UUID.randomUUID().toString())
                    .putString(KEY_DEVICE_NAME, model.trim())
                    .putBoolean(KEY_AUTO_COPY, true)
                    .putBoolean(KEY_AUTO_SYNC_CLIP, false)
                    .putString(KEY_SAVE_TREE_URI, "")
                    .putString(KEY_SAVE_DIR_LABEL, "Downloads/AlterDrop")
                    .putString(KEY_THEME, "dark")
                    .putString(KEY_HISTORY, "[]")
                    .apply();
        }
    }

    public synchronized String getDeviceId() {
        return prefs.getString(KEY_DEVICE_ID, UUID.randomUUID().toString());
    }

    public synchronized String getDeviceName() {
        return prefs.getString(KEY_DEVICE_NAME, Build.MODEL);
    }

    public synchronized boolean isAutoCopyText() {
        return prefs.getBoolean(KEY_AUTO_COPY, true);
    }

    public synchronized boolean isAutoSyncClipboard() {
        return prefs.getBoolean(KEY_AUTO_SYNC_CLIP, false);
    }

    public synchronized String getSaveTreeUri() {
        return prefs.getString(KEY_SAVE_TREE_URI, "");
    }

    public synchronized String getSaveDirLabel() {
        return prefs.getString(KEY_SAVE_DIR_LABEL, "Downloads/AlterDrop");
    }

    public synchronized String getTheme() {
        return prefs.getString(KEY_THEME, "dark");
    }

    public synchronized JSONObject getConfigJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("deviceId", getDeviceId());
            obj.put("deviceName", getDeviceName());
            obj.put("saveDir", getSaveDirLabel());
            obj.put("saveTreeUri", getSaveTreeUri());
            obj.put("autoCopyText", isAutoCopyText());
            obj.put("autoSyncClipboard", isAutoSyncClipboard());
            obj.put("theme", getTheme());
        } catch (Exception ignored) {}
        return obj;
    }

    public synchronized void updateConfig(JSONObject patch) {
        SharedPreferences.Editor ed = prefs.edit();
        if (patch.has("deviceName")) {
            String name = patch.optString("deviceName", "").trim();
            if (!name.isEmpty()) {
                ed.putString(KEY_DEVICE_NAME, name.length() > 40 ? name.substring(0, 40) : name);
            }
        }
        if (patch.has("autoCopyText")) {
            ed.putBoolean(KEY_AUTO_COPY, patch.optBoolean("autoCopyText", true));
        }
        if (patch.has("autoSyncClipboard")) {
            ed.putBoolean(KEY_AUTO_SYNC_CLIP, patch.optBoolean("autoSyncClipboard", false));
        }
        if (patch.has("saveTreeUri")) {
            ed.putString(KEY_SAVE_TREE_URI, patch.optString("saveTreeUri", ""));
        }
        if (patch.has("saveDir")) {
            ed.putString(KEY_SAVE_DIR_LABEL, patch.optString("saveDir", "Downloads/AlterDrop"));
        }
        if (patch.has("theme")) {
            String t = patch.optString("theme", "dark");
            if ("light".equals(t) || "dark".equals(t)) {
                ed.putString(KEY_THEME, t);
            }
        }
        ed.apply();
    }

    public synchronized JSONArray getHistory() {
        try {
            return new JSONArray(prefs.getString(KEY_HISTORY, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public synchronized void upsertHistoryItem(JSONObject item) {
        String id = item.optString("id", "");
        JSONArray arr = getHistory();
        JSONArray next = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject existing = arr.optJSONObject(i);
            if (existing != null && id.equals(existing.optString("id", ""))) {
                if (!item.has("pinned") && existing.optBoolean("pinned", false)) {
                    try { item.put("pinned", true); } catch (Exception ignored) {}
                }
                next.put(item);
                replaced = true;
            } else if (existing != null) {
                next.put(existing);
            }
        }
        if (!replaced) {
            next.put(item);
        }
        next = trimHistory(next);
        prefs.edit().putString(KEY_HISTORY, next.toString()).apply();
    }

    private JSONArray trimHistory(JSONArray arr) {
        if (arr.length() <= MAX_HISTORY) return arr;
        int pinnedCount = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optBoolean("pinned", false)) pinnedCount++;
        }
        int keepUnpinned = Math.max(0, MAX_HISTORY - pinnedCount);
        int totalUnpinned = arr.length() - pinnedCount;
        int skipUnpinned = Math.max(0, totalUnpinned - keepUnpinned);

        JSONArray out = new JSONArray();
        int skipped = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (o.optBoolean("pinned", false)) {
                out.put(o);
            } else if (skipped < skipUnpinned) {
                skipped++;
            } else {
                out.put(o);
            }
        }
        return out;
    }

    public synchronized JSONObject togglePin(String id) {
        JSONArray arr = getHistory();
        JSONObject toggled = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) {
                try {
                    boolean nextPin = !o.optBoolean("pinned", false);
                    o.put("pinned", nextPin);
                    toggled = o;
                } catch (Exception ignored) {}
                break;
            }
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply();
        return toggled;
    }

    public synchronized JSONArray clearHistory(boolean keepPinned) {
        if (!keepPinned) {
            prefs.edit().putString(KEY_HISTORY, "[]").apply();
            return new JSONArray();
        }
        JSONArray arr = getHistory();
        JSONArray kept = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optBoolean("pinned", false)) {
                kept.put(o);
            }
        }
        prefs.edit().putString(KEY_HISTORY, kept.toString()).apply();
        return kept;
    }
}
