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
    private static final String KEY_THEME = "theme";
    private static final String KEY_HISTORY = "history";
    private static final int MAX_HISTORY = 80;

    private final SharedPreferences prefs;

    public AppStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.contains(KEY_DEVICE_ID)) {
            String model = (Build.MANUFACTURER != null ? Build.MANUFACTURER + " " : "") + Build.MODEL;
            prefs.edit()
                    .putString(KEY_DEVICE_ID, UUID.randomUUID().toString())
                    .putString(KEY_DEVICE_NAME, model.trim())
                    .putBoolean(KEY_AUTO_COPY, true)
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

    public synchronized String getTheme() {
        return prefs.getString(KEY_THEME, "dark");
    }

    public synchronized JSONObject getConfigJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("deviceId", getDeviceId());
            obj.put("deviceName", getDeviceName());
            obj.put("saveDir", "Downloads/AlterDrop");
            obj.put("autoCopyText", isAutoCopyText());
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
                next.put(item);
                replaced = true;
            } else if (existing != null) {
                next.put(existing);
            }
        }
        if (!replaced) {
            next.put(item);
        }
        if (next.length() > MAX_HISTORY) {
            JSONArray trimmed = new JSONArray();
            for (int i = next.length() - MAX_HISTORY; i < next.length(); i++) {
                trimmed.put(next.opt(i));
            }
            next = trimmed;
        }
        prefs.edit().putString(KEY_HISTORY, next.toString()).apply();
    }

    public synchronized void clearHistory() {
        prefs.edit().putString(KEY_HISTORY, "[]").apply();
    }
}
