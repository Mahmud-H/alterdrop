package com.alterdrop.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AndroidUpdater {
    public static final String REPO_OWNER = "Mahmud-H";
    public static final String REPO_NAME = "alterdrop";
    public static final String APP_VERSION = "1.1.1";
    public static final int APP_VERSION_CODE = 3;

    public static final String VERSION_JSON_URL =
            "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/releases/latest/download/version.json";
    public static final String API_LATEST_URL =
            "https://api.github.com/repos/" + REPO_OWNER + "/" + REPO_NAME + "/releases/latest";
    public static final String RAW_UI_URL =
            "https://raw.githubusercontent.com/" + REPO_OWNER + "/" + REPO_NAME + "/main/shared/index.html";
    public static final String RELEASES_PAGE_URL =
            "https://github.com/" + REPO_OWNER + "/" + REPO_NAME + "/releases";

    public interface ProgressCallback {
        void onProgress(int percent, long received, long total);
    }

    private final Context context;
    private volatile String latestApkUrl = "";
    private volatile String latestVersion = APP_VERSION;
    private volatile File downloadedApk = null;

    public AndroidUpdater(Context context) {
        this.context = context.getApplicationContext();
    }

    public static class UiLoadResult {
        public final String html;
        public final boolean fromCache;

        public UiLoadResult(String html, boolean fromCache) {
            this.html = html;
            this.fromCache = fromCache;
        }
    }

    private static class UiMeta {
        final boolean valid;
        final int minNative;
        final int uiRev;

        UiMeta(boolean valid, int minNative, int uiRev) {
            this.valid = valid;
            this.minNative = minNative;
            this.uiRev = uiRev;
        }
    }

    private File cacheFile() {
        return new File(context.getFilesDir(), "ui-cache.html");
    }

    private File badFlagFile() {
        return new File(context.getFilesDir(), "ui-cache.bad");
    }

    public void markUiBad() {
        try {
            new FileOutputStream(badFlagFile()).close();
        } catch (Exception ignored) {}
    }

    private static UiMeta parseUiMeta(String html) {
        if (html == null || !html.contains("<!--ALTERDROP-UI-V1-->") || html.length() < 5000) {
            return new UiMeta(false, 999999, 0);
        }
        int minNative = 999999;
        int uiRev = 0;
        Matcher m1 = Pattern.compile("<!--ALTERDROP-MIN-NATIVE:(\\d+)-->").matcher(html);
        if (m1.find()) minNative = Integer.parseInt(m1.group(1));
        Matcher m2 = Pattern.compile("<!--ALTERDROP-UI-REV:(\\d+)-->").matcher(html);
        if (m2.find()) uiRev = Integer.parseInt(m2.group(1));
        return new UiMeta(true, minNative, uiRev);
    }

    public UiLoadResult loadHtml() {
        File cached = cacheFile();
        if (cached.exists() && !badFlagFile().exists()) {
            try {
                String html = readStreamString(new FileInputStream(cached));
                UiMeta meta = parseUiMeta(html);
                if (meta.valid && meta.minNative <= APP_VERSION_CODE) {
                    return new UiLoadResult(html, true);
                }
            } catch (Exception ignored) {}
        }
        try {
            String bundled = readStreamString(context.getAssets().open("index.html"));
            return new UiLoadResult(bundled, false);
        } catch (Exception e) {
            return new UiLoadResult("<html><body><h2>AlterDrop UI missing</h2></body></html>", false);
        }
    }

    public JSONObject checkForUpdates() {
        JSONObject out = new JSONObject();
        try {
            JSONObject info = null;
            try {
                String raw = fetchText(VERSION_JSON_URL + "?t=" + System.currentTimeMillis());
                info = new JSONObject(raw);
            } catch (Exception ignored) {
                String apiRaw = fetchText(API_LATEST_URL);
                JSONObject rel = new JSONObject(apiRaw);
                info = new JSONObject();
                info.put("version", rel.optString("tag_name", APP_VERSION).replaceFirst("^[vV]", ""));
                info.put("versionCode", 0);
                info.put("notes", rel.optString("body", ""));
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null && a.optString("name", "").toLowerCase().endsWith(".apk")) {
                            info.put("apkUrl", a.optString("browser_download_url", ""));
                            break;
                        }
                    }
                }
            }

            boolean uiUpdated = false;
            try {
                String remoteHtml = fetchText(RAW_UI_URL + "?t=" + System.currentTimeMillis());
                UiMeta remoteMeta = parseUiMeta(remoteHtml);
                UiMeta localMeta = parseUiMeta(loadHtml().html);
                if (remoteMeta.valid && remoteMeta.minNative <= APP_VERSION_CODE && remoteMeta.uiRev > localMeta.uiRev) {
                    File tmp = new File(context.getFilesDir(), "ui-cache.html.tmp");
                    FileOutputStream fos = new FileOutputStream(tmp);
                    try {
                        fos.write(remoteHtml.getBytes(StandardCharsets.UTF_8));
                    } finally {
                        fos.close();
                    }
                    if (tmp.renameTo(cacheFile())) {
                        badFlagFile().delete();
                        uiUpdated = true;
                    }
                }
            } catch (Exception ignored) {}

            latestVersion = info.optString("version", APP_VERSION);
            latestApkUrl = info.optString("apkUrl", "");
            int remoteCode = info.optInt("versionCode", 0);
            boolean hasNewBinary = !latestApkUrl.isEmpty()
                    && (compareSemver(latestVersion, APP_VERSION) > 0 || remoteCode > APP_VERSION_CODE);

            out.put("ok", true);
            out.put("currentVersion", APP_VERSION);
            out.put("currentVersionCode", APP_VERSION_CODE);
            out.put("latestVersion", latestVersion);
            out.put("notes", info.optString("notes", ""));
            out.put("apkUrl", latestApkUrl);
            out.put("hasUpdate", hasNewBinary);
            out.put("uiUpdated", uiUpdated);
            out.put("releasesPage", RELEASES_PAGE_URL);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public JSONObject downloadApk(ProgressCallback cb) {
        JSONObject res = new JSONObject();
        try {
            if (latestApkUrl == null || latestApkUrl.isEmpty()) {
                JSONObject chk = checkForUpdates();
                if (!chk.optBoolean("ok")) return chk;
            }
            if (latestApkUrl == null || latestApkUrl.isEmpty()) {
                throw new IOException("No APK found in latest release");
            }

            File updatesDir = new File(context.getCacheDir(), "updates");
            if (!updatesDir.exists()) updatesDir.mkdirs();
            File part = new File(updatesDir, "AlterDrop-update.apk.part");
            File dest = new File(updatesDir, "AlterDrop-update.apk");
            if (part.exists()) part.delete();

            HttpURLConnection conn = openWithRedirects(latestApkUrl, 8, 25000);
            if (conn.getResponseCode() != 200) {
                throw new IOException("Download failed: HTTP " + conn.getResponseCode());
            }

            long total = conn.getContentLength();
            long received = 0;
            long lastEmit = 0;
            InputStream in = conn.getInputStream();
            FileOutputStream out = new FileOutputStream(part);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    received += n;
                    long now = System.currentTimeMillis();
                    if (cb != null && now - lastEmit >= 150) {
                        lastEmit = now;
                        int pct = total > 0 ? (int) Math.min(99, (received * 100L) / total) : 0;
                        cb.onProgress(pct, received, total);
                    }
                }
                out.flush();
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { out.close(); } catch (Exception ignored) {}
                conn.disconnect();
            }

            if (part.length() < 20000 || !startsWithZipMagic(part)) {
                part.delete();
                throw new IOException("Downloaded file is not a valid APK");
            }
            if (dest.exists()) dest.delete();
            if (!part.renameTo(dest)) {
                throw new IOException("Could not save downloaded APK");
            }
            downloadedApk = dest;
            if (cb != null) cb.onProgress(100, dest.length(), dest.length());
            res.put("ok", true);
            res.put("path", dest.getAbsolutePath());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject installDownloadedApk(Activity activity) {
        JSONObject res = new JSONObject();
        try {
            if (downloadedApk == null || !downloadedApk.exists()) {
                File candidate = new File(new File(context.getCacheDir(), "updates"), "AlterDrop-update.apk");
                if (candidate.exists()) downloadedApk = candidate;
            }
            if (downloadedApk == null || !downloadedApk.exists()) {
                throw new IOException("Please download the update first");
            }

            if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
                Intent permIntent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())
                );
                activity.startActivity(permIntent);
                res.put("ok", true);
                res.put("needsPermission", true);
                return res;
            }

            Uri contentUri = Uri.parse("content://com.alterdrop.app.apkprovider/" + downloadedApk.getName());
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(installIntent);
            res.put("ok", true);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private static boolean startsWithZipMagic(File f) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            int b0 = fis.read();
            int b1 = fis.read();
            return b0 == 0x50 && b1 == 0x4B; // "PK"
        } catch (Exception e) {
            return false;
        } finally {
            if (fis != null) try { fis.close(); } catch (Exception ignored) {}
        }
    }

    private static HttpURLConnection openWithRedirects(String urlStr, int maxRedirects, int readTimeoutMs) throws IOException {
        String current = urlStr;
        for (int i = 0; i <= maxRedirects; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "AlterDrop/" + APP_VERSION);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static String fetchText(String urlStr) throws IOException {
        HttpURLConnection conn = openWithRedirects(urlStr, 6, 12000);
        try {
            if (conn.getResponseCode() != 200) {
                throw new IOException("HTTP " + conn.getResponseCode());
            }
            return readStreamString(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    private static String readStreamString(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    public static int compareSemver(String a, String b) {
        String[] pa = String.valueOf(a).replaceFirst("^[vV]", "").split("\\.");
        String[] pb = String.valueOf(b).replaceFirst("^[vV]", "").split("\\.");
        for (int i = 0; i < 3; i++) {
            int na = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int nb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (na > nb) return 1;
            if (na < nb) return -1;
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }
}
