package com.alterdrop.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements TransferService.ServiceEventListener {
    private static final int REQ_PICK_FILES = 1001;
    private static final int REQ_NOTIF_PERM = 1002;
    private static final int REQ_PICK_TREE = 1003;

    private WebView webView;
    private TransferService service;
    private AndroidUpdater updater;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean uiReadyFlag = false;
    private boolean serviceBound = false;
    private String pendingFileTargetId = "";

    private String lastSyncedClip = "";
    private String ignoreIncomingClip = null;

    private final List<Uri> pendingShareUris = new ArrayList<>();
    private final List<String> pendingShareTexts = new ArrayList<>();

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((TransferService.LocalBinder) binder).getService();
            serviceBound = true;
            service.setEventListener(MainActivity.this);
            service.setAppInForeground(true);
            pushFullStateToJs();
            flushPendingShares();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
            service = null;
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pushFullStateToJs();
            }
        });
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        setContentView(webView);
        updater = new AndroidUpdater(this);
        loadActiveHtml();

        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        JSONObject info = updater.checkForUpdates();
                        if (info.optBoolean("ok") && (info.optBoolean("hasUpdate") || info.optBoolean("uiUpdated"))) {
                            emitToJs("update-available", info);
                        }
                    }
                }).start();
            }
        }, 2500);

        Intent svcIntent = new Intent(this, TransferService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent);
        } else {
            startService(svcIntent);
        }
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE);

        requestNotifPermIfNeeded();
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (service != null) {
            service.setAppInForeground(true);
            service.refreshDiscovery();
            pushFullStateToJs();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            maybeAutoSyncClipboard();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (service != null) {
            service.setAppInForeground(false);
        }
    }

    @Override
    protected void onDestroy() {
        if (serviceBound) {
            if (service != null) service.setEventListener(null);
            unbindService(conn);
            serviceBound = false;
        }
        super.onDestroy();
    }

    private void maybeAutoSyncClipboard() {
        if (service == null || !service.getStore().isAutoSyncClipboard()) return;
        if (service.resolveTargetPeer("") == null) return;
        String current = readClipboardText();
        if (current.trim().isEmpty() || current.length() > 100000) return;
        if (current.equals(lastSyncedClip)) return;
        lastSyncedClip = current;
        if (ignoreIncomingClip != null && current.equals(ignoreIncomingClip)) {
            ignoreIncomingClip = null;
            return;
        }
        final String toSend = current;
        new Thread(new Runnable() {
            @Override
            public void run() {
                service.sendText(toSend, "");
            }
        }).start();
    }

    private String readClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (cs != null) return cs.toString();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private void requestNotifPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
            }
        }
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String copyClip = intent.getStringExtra("copy_text");
        if (copyClip != null && !copyClip.isEmpty()) {
            copyToClipboard(copyClip);
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show();
        }

        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream != null) {
                synchronized (pendingShareUris) {
                    pendingShareUris.add(stream);
                }
            } else if (text != null && !text.trim().isEmpty()) {
                synchronized (pendingShareTexts) {
                    pendingShareTexts.add(text);
                }
            }
            flushPendingShares();
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (streams != null && !streams.isEmpty()) {
                synchronized (pendingShareUris) {
                    pendingShareUris.addAll(streams);
                }
                flushPendingShares();
            }
        }
    }

    private void flushPendingShares() {
        if (service == null) return;
        TransferService.PeerInfo peer = service.resolveTargetPeer("");
        if (peer == null) return;

        List<Uri> urisToSend = new ArrayList<>();
        synchronized (pendingShareUris) {
            if (!pendingShareUris.isEmpty()) {
                urisToSend.addAll(pendingShareUris);
                pendingShareUris.clear();
            }
        }
        if (!urisToSend.isEmpty()) {
            service.sendFilesAsync(urisToSend, "");
            final int count = urisToSend.size();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, "Sending " + count + " shared item(s)...", Toast.LENGTH_SHORT).show();
                }
            });
        }

        final List<String> textsToSend = new ArrayList<>();
        synchronized (pendingShareTexts) {
            if (!pendingShareTexts.isEmpty()) {
                textsToSend.addAll(pendingShareTexts);
                pendingShareTexts.clear();
            }
        }
        if (!textsToSend.isEmpty()) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    for (String txt : textsToSend) {
                        JSONObject res = service.sendText(txt, "");
                        if (res.optBoolean("ok") && res.optJSONObject("item") != null) {
                            emitToJs("item-added", res.optJSONObject("item"));
                        }
                    }
                }
            }).start();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FILES && resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                ClipData cd = data.getClipData();
                for (int i = 0; i < cd.getItemCount(); i++) {
                    Uri u = cd.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty() && service != null) {
                service.sendFilesAsync(uris, pendingFileTargetId);
            }
        } else if (requestCode == REQ_PICK_TREE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri treeUri = data.getData();
            try {
                final int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                getContentResolver().takePersistableUriPermission(treeUri, takeFlags);
            } catch (Exception ignored) {}
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            String label = docId != null ? docId.replace("primary:", "Internal/") : "Custom Folder";
            AppStore st = service != null ? service.getStore() : new AppStore(this);
            try {
                JSONObject patch = new JSONObject();
                patch.put("saveTreeUri", treeUri.toString());
                patch.put("saveDir", label);
                st.updateConfig(patch);
                emitToJs("config-updated", st.getConfigJson());
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onEvent(String type, JSONObject payload) {
        emitToJs(type, payload);
    }

    @Override
    public void onPeersChanged(JSONArray peers) {
        emitArrayToJs("peers-changed", peers);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                flushPendingShares();
            }
        });
    }

    @Override
    public void onTextReceivedForClipboard(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                ignoreIncomingClip = text;
                lastSyncedClip = text;
                copyToClipboard(text);
            }
        });
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("AlterDrop", text));
            }
        } catch (Exception ignored) {}
    }

    private void emitToJs(String type, JSONObject payload) {
        final String js = "window.__alterEvent && window.__alterEvent("
                + JSONObject.quote(type) + ", " + (payload != null ? payload.toString() : "null") + ");";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) webView.evaluateJavascript(js, null);
            }
        });
    }

    private void emitArrayToJs(String type, JSONArray payload) {
        final String js = "window.__alterEvent && window.__alterEvent("
                + JSONObject.quote(type) + ", " + (payload != null ? payload.toString() : "[]") + ");";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) webView.evaluateJavascript(js, null);
            }
        });
    }

    private void loadActiveHtml() {
        final AndroidUpdater.UiLoadResult res = updater.loadHtml();
        uiReadyFlag = false;
        webView.loadDataWithBaseURL("https://alterdrop.local/", res.html, "text/html", "utf-8", null);
        if (res.fromCache) {
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!uiReadyFlag) {
                        updater.markUiBad();
                        loadActiveHtml();
                    }
                }
            }, 8000);
        }
    }

    private void pushFullStateToJs() {
        if (service == null) return;
        emitArrayToJs("peers-changed", service.getPeersJson());
        emitToJs("network-info", service.getNetworkInfoJson());
        emitArrayToJs("history-sync", service.getStore().getHistory());
    }

    private class AndroidBridge {
        @JavascriptInterface
        public String getState() {
            JSONObject obj = new JSONObject();
            try {
                if (service != null) {
                    obj.put("identity", service.getIdentityJson());
                    obj.put("config", service.getStore().getConfigJson());
                    obj.put("peers", service.getPeersJson());
                    obj.put("history", service.getStore().getHistory());
                    obj.put("networkInfo", service.getNetworkInfoJson());
                } else {
                    AppStore s = new AppStore(MainActivity.this);
                    obj.put("config", s.getConfigJson());
                    obj.put("peers", new JSONArray());
                    obj.put("history", s.getHistory());
                }
                obj.put("appVersion", AndroidUpdater.APP_VERSION);
                obj.put("releasesPage", AndroidUpdater.RELEASES_PAGE_URL);
            } catch (Exception ignored) {}
            return obj.toString();
        }

        @JavascriptInterface
        public String updateConfig(String patchJson) {
            JSONObject res = new JSONObject();
            try {
                JSONObject patch = new JSONObject(patchJson);
                AppStore st = service != null ? service.getStore() : new AppStore(MainActivity.this);
                st.updateConfig(patch);
                if (patch.has("deviceName") && service != null) {
                    service.refreshDiscovery();
                }
                res.put("ok", true);
                res.put("config", st.getConfigJson());
            } catch (Exception e) {
                try { res.put("ok", false); res.put("error", e.getMessage()); } catch (Exception ignored) {}
            }
            return res.toString();
        }

        @JavascriptInterface
        public String pickSaveDir() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(i, REQ_PICK_TREE);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Folder picker unavailable", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            return "{\"ok\":true,\"async\":true}";
        }

        @JavascriptInterface
        public String resetSaveDir() {
            AppStore st = service != null ? service.getStore() : new AppStore(MainActivity.this);
            try {
                JSONObject patch = new JSONObject();
                patch.put("saveTreeUri", "");
                patch.put("saveDir", "Downloads/AlterDrop");
                st.updateConfig(patch);
            } catch (Exception ignored) {}
            JSONObject res = new JSONObject();
            try {
                res.put("ok", true);
                res.put("saveDir", "Downloads/AlterDrop");
            } catch (Exception ignored) {}
            return res.toString();
        }

        @JavascriptInterface
        public String sendText(String text, String targetId) {
            if (service == null) return "{\"ok\":false,\"error\":\"Service starting...\"}";
            lastSyncedClip = text;
            return service.sendText(text, targetId).toString();
        }

        @JavascriptInterface
        public String pasteAndSend(final String targetId) {
            if (service == null) return "{\"ok\":false,\"error\":\"Service starting...\"}";
            final String[] clipHolder = new String[1];
            final String[] errHolder = new String[1];
            final Object lock = new Object();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    synchronized (lock) {
                        try {
                            clipHolder[0] = readClipboardText();
                        } catch (Exception e) {
                            errHolder[0] = e.getMessage();
                        }
                        lock.notifyAll();
                    }
                }
            });
            synchronized (lock) {
                if (clipHolder[0] == null && errHolder[0] == null) {
                    try { lock.wait(1500); } catch (InterruptedException ignored) {}
                }
            }
            if (errHolder[0] != null) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(errHolder[0]) + "}";
            }
            if (clipHolder[0] == null || clipHolder[0].trim().isEmpty()) {
                return "{\"ok\":false,\"error\":\"Clipboard is empty\"}";
            }
            lastSyncedClip = clipHolder[0];
            return service.sendText(clipHolder[0], targetId).toString();
        }

        @JavascriptInterface
        public String pickFiles(String targetId) {
            pendingFileTargetId = targetId == null ? "" : targetId;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(i, "Select files to send"), REQ_PICK_FILES);
                }
            });
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String getPreview(String uriStr) {
            JSONObject res = new JSONObject();
            try {
                if (uriStr == null || uriStr.isEmpty()) return "{\"ok\":false}";
                Uri uri = Uri.parse(uriStr);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                InputStream in1 = getContentResolver().openInputStream(uri);
                if (in1 == null) return "{\"ok\":false}";
                BitmapFactory.decodeStream(in1, null, opts);
                in1.close();

                int maxDim = Math.max(opts.outWidth, opts.outHeight);
                int sample = 1;
                while (maxDim / sample > 480) sample *= 2;

                BitmapFactory.Options opts2 = new BitmapFactory.Options();
                opts2.inSampleSize = sample;
                InputStream in2 = getContentResolver().openInputStream(uri);
                if (in2 == null) return "{\"ok\":false}";
                Bitmap bmp = BitmapFactory.decodeStream(in2, null, opts2);
                in2.close();
                if (bmp == null) return "{\"ok\":false}";

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 76, baos);
                bmp.recycle();
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                res.put("ok", true);
                res.put("dataUrl", "data:image/jpeg;base64," + b64);
            } catch (Exception e) {
                try { res.put("ok", false); } catch (Exception ignored) {}
            }
            return res.toString();
        }

        @JavascriptInterface
        public String copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    ignoreIncomingClip = text;
                    lastSyncedClip = text;
                    copyToClipboard(text);
                    Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
                }
            });
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String openFile(String uriStr) {
            try {
                if (uriStr == null || uriStr.isEmpty()) return "{\"ok\":false}";
                Uri uri = Uri.parse(uriStr);
                Intent i = new Intent(Intent.ACTION_VIEW);
                String mime = getContentResolver().getType(uri);
                i.setDataAndType(uri, mime != null ? mime : "*/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return "{\"ok\":true}";
            } catch (Exception e) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(MainActivity.this, "Saved in Downloads/AlterDrop", Toast.LENGTH_SHORT).show();
                    }
                });
                return "{\"ok\":false,\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface
        public String openUrl(String url) {
            try {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(i);
                    return "{\"ok\":true}";
                }
            } catch (Exception ignored) {}
            return "{\"ok\":false}";
        }

        @JavascriptInterface
        public String refreshDiscovery() {
            JSONObject res = new JSONObject();
            try {
                if (service != null) {
                    service.refreshDiscovery();
                    res.put("ok", true);
                    res.put("networkInfo", service.getNetworkInfoJson());
                } else {
                    res.put("ok", false);
                }
            } catch (Exception ignored) {}
            return res.toString();
        }

        @JavascriptInterface
        public String connectIp(String ip, int port) {
            if (service == null) return "{\"ok\":false,\"error\":\"Service not ready\"}";
            return service.connectManualIp(ip, port).toString();
        }

        @JavascriptInterface
        public String cancelTransfer(String transferId) {
            if (service != null) service.cancelTransfer(transferId);
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String resumeTransfer(String transferId) {
            if (service == null) return "{\"ok\":false,\"error\":\"Service not ready\"}";
            return service.resumeTransfer(transferId).toString();
        }

        @JavascriptInterface
        public String togglePin(String id) {
            AppStore st = service != null ? service.getStore() : new AppStore(MainActivity.this);
            JSONObject item = st.togglePin(id);
            JSONObject res = new JSONObject();
            try {
                res.put("ok", item != null);
                if (item != null) res.put("item", item);
            } catch (Exception ignored) {}
            return res.toString();
        }

        @JavascriptInterface
        public String runSpeedTest(final String targetId) {
            if (service == null) return "{\"ok\":false,\"error\":\"Service not ready\"}";
            new Thread(new Runnable() {
                @Override
                public void run() {
                    JSONObject res = service.runSpeedTest(targetId);
                    emitToJs("speedtest-result", res);
                }
            }).start();
            return "{\"ok\":true,\"async\":true}";
        }

        @JavascriptInterface
        public String clearHistory(boolean includePinned) {
            AppStore st = service != null ? service.getStore() : new AppStore(MainActivity.this);
            JSONArray rem = st.clearHistory(!includePinned);
            JSONObject res = new JSONObject();
            try {
                res.put("ok", true);
                res.put("remaining", rem);
            } catch (Exception ignored) {}
            return res.toString();
        }

        @JavascriptInterface
        public String uiReady() {
            uiReadyFlag = true;
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String reloadUi() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    loadActiveHtml();
                }
            });
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String openReleases() {
            return openUrl(AndroidUpdater.RELEASES_PAGE_URL);
        }

        @JavascriptInterface
        public String checkUpdate() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    JSONObject res = updater.checkForUpdates();
                    emitToJs("update-check-result", res);
                }
            }).start();
            return "{\"ok\":true,\"async\":true}";
        }

        @JavascriptInterface
        public String downloadUpdate() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    JSONObject res = updater.downloadApk(new AndroidUpdater.ProgressCallback() {
                        @Override
                        public void onProgress(int percent, long received, long total) {
                            try {
                                JSONObject p = new JSONObject();
                                p.put("percent", percent);
                                p.put("received", received);
                                p.put("total", total);
                                emitToJs("update-progress", p);
                            } catch (Exception ignored) {}
                        }
                    });
                    emitToJs("update-download-done", res);
                }
            }).start();
            return "{\"ok\":true,\"async\":true}";
        }

        @JavascriptInterface
        public String installUpdate() {
            final JSONObject res = updater.installDownloadedApk(MainActivity.this);
            if (res.optBoolean("needsPermission")) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(MainActivity.this, "Allow 'Install unknown apps' then tap Install again", Toast.LENGTH_LONG).show();
                    }
                });
            }
            return res.toString();
        }
    }
}
