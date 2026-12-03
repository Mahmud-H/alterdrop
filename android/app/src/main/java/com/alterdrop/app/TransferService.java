package com.alterdrop.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class TransferService extends Service {
    public interface ServiceEventListener {
        void onEvent(String type, JSONObject payload);
        void onPeersChanged(JSONArray peers);
        void onTextReceivedForClipboard(String text);
    }

    public static class PeerInfo {
        public String deviceId;
        public String deviceName;
        public String platform;
        public String ip;
        public int httpPort;
        public boolean connected;
        public boolean manual;
        public long lastDiscoveredAt;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("deviceId", deviceId);
                o.put("deviceName", deviceName);
                o.put("platform", platform);
                o.put("ip", ip);
                o.put("httpPort", httpPort);
                o.put("connected", connected);
                o.put("manual", manual);
            } catch (Exception ignored) {}
            return o;
        }
    }

    private static class OutgoingEntry {
        final Uri uri;
        final NetUtils.UriMeta meta;
        final String targetDeviceId;
        final long ts;

        OutgoingEntry(Uri uri, NetUtils.UriMeta meta, String targetDeviceId, long ts) {
            this.uri = uri;
            this.meta = meta;
            this.targetDeviceId = targetDeviceId;
            this.ts = ts;
        }
    }

    public class LocalBinder extends Binder {
        public TransferService getService() {
            return TransferService.this;
        }
    }

    private static final String CHANNEL_SERVICE = "alterdrop_service";
    private static final String CHANNEL_ALERTS = "alterdrop_alerts";
    private static final int NOTIF_SERVICE_ID = 101;
    private static final int CHUNK_SIZE = 128 * 1024;
    private static final long PROGRESS_INTERVAL_MS = 150;

    private final IBinder binder = new LocalBinder();
    private AppStore store;
    private volatile ServiceEventListener eventListener;
    private volatile boolean appInForeground = false;

    private WifiManager.MulticastLock multicastLock;
    private ServerSocket httpServer;
    private DatagramSocket udpSocket;
    private int actualHttpPort = NetUtils.DEFAULT_HTTP_PORT;
    private volatile boolean running = false;

    private ExecutorService ioExecutor;
    private ExecutorService transferExecutor;
    private ScheduledExecutorService scheduler;

    private final ConcurrentHashMap<String, PeerInfo> peers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WebSocketConn> wsByPeer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> connectingPeers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, OutgoingEntry> outgoingPulls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> pendingVerifications = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicBoolean> activeCancels = new ConcurrentHashMap<>();

    @Override
    public void onCreate() {
        super.onCreate();
        store = new AppStore(this);
        ioExecutor = Executors.newCachedThreadPool();
        transferExecutor = Executors.newFixedThreadPool(4);
        scheduler = Executors.newSingleThreadScheduledExecutor();
        createNotificationChannels();
        startForegroundCompat();
        startNetworking();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (scheduler != null) scheduler.shutdownNow();
        if (ioExecutor != null) ioExecutor.shutdownNow();
        if (transferExecutor != null) transferExecutor.shutdownNow();
        for (WebSocketConn ws : wsByPeer.values()) ws.close();
        wsByPeer.clear();
        try { if (udpSocket != null) udpSocket.close(); } catch (Exception ignored) {}
        try { if (httpServer != null) httpServer.close(); } catch (Exception ignored) {}
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    public void setEventListener(ServiceEventListener listener) {
        this.eventListener = listener;
    }

    public void setAppInForeground(boolean fg) {
        this.appInForeground = fg;
    }

    public AppStore getStore() {
        return store;
    }

    public JSONObject getIdentityJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("deviceId", store.getDeviceId());
            o.put("deviceName", store.getDeviceName());
            o.put("platform", "android");
            o.put("httpPort", actualHttpPort);
        } catch (Exception ignored) {}
        return o;
    }

    public JSONArray getPeersJson() {
        JSONArray arr = new JSONArray();
        for (PeerInfo p : peers.values()) {
            arr.put(p.toJson());
        }
        return arr;
    }

    public JSONObject getNetworkInfoJson() {
        NetUtils.NetworkSnapshot snap = NetUtils.getLocalNetworkInfo();
        JSONObject o = new JSONObject();
        try {
            o.put("deviceId", store.getDeviceId());
            o.put("deviceName", store.getDeviceName());
            o.put("platform", "android");
            o.put("httpPort", actualHttpPort);
            o.put("discoveryPort", NetUtils.DISCOVERY_PORT);
            o.put("interfaces", NetUtils.interfacesToJson(snap));
        } catch (Exception ignored) {}
        return o;
    }

    private File getPartsDir() {
        File d = new File(getCacheDir(), "parts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel svcCh = new NotificationChannel(
                    CHANNEL_SERVICE, "AlterDrop LAN Service", NotificationManager.IMPORTANCE_LOW);
            svcCh.setShowBadge(false);
            nm.createNotificationChannel(svcCh);

            NotificationChannel alertCh = new NotificationChannel(
                    CHANNEL_ALERTS, "Incoming Transfers", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(alertCh);
        }
    }

    private void startForegroundCompat() {
        Notification notif = buildStatusNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_SERVICE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_SERVICE_ID, notif);
        }
    }

    private Notification buildStatusNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int connectedCount = 0;
        StringBuilder names = new StringBuilder();
        for (PeerInfo p : peers.values()) {
            if (p.connected) {
                if (connectedCount > 0) names.append(", ");
                names.append(p.deviceName);
                connectedCount++;
            }
        }
        String text = connectedCount > 0
                ? "Connected to " + names
                : "Ready on Wi-Fi · Waiting for PC";

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_SERVICE)
                : new Notification.Builder(this);
        return b.setContentTitle("AlterDrop")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateServiceNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_SERVICE_ID, buildStatusNotification());
        } catch (Exception ignored) {}
    }

    private void postAlertNotification(String title, String body, String clipText) {
        if (appInForeground) return;
        try {
            Intent openIntent = new Intent(this, MainActivity.class);
            if (clipText != null) {
                openIntent.putExtra("copy_text", clipText);
            }
            PendingIntent pi = PendingIntent.getActivity(
                    this, (int) System.currentTimeMillis(), openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ALERTS)
                    : new Notification.Builder(this);
            Notification n = b.setContentTitle(title)
                    .setContentText(body.length() > 140 ? body.substring(0, 137) + "..." : body)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify((int) (System.currentTimeMillis() & 0x7FFFFFFF), n);
        } catch (Exception ignored) {}
    }

    private void startNetworking() {
        running = true;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("AlterDropLock");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}

        startHttpServer();
        startUdpDiscovery();

        scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                refreshDiscovery();
                pruneAndPing();
            }
        }, 200, 1800, TimeUnit.MILLISECONDS);
    }

    private void startHttpServer() {
        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    httpServer = new ServerSocket();
                    httpServer.setReuseAddress(true);
                    try {
                        httpServer.bind(new InetSocketAddress(NetUtils.DEFAULT_HTTP_PORT));
                    } catch (IOException busy) {
                        httpServer.bind(new InetSocketAddress(0));
                    }
                    actualHttpPort = httpServer.getLocalPort();
                    while (running) {
                        final Socket client = httpServer.accept();
                        ioExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                handleClientSocket(client);
                            }
                        });
                    }
                } catch (Exception ignored) {}
            }
        }, "AlterDrop-HTTP");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void startUdpDiscovery() {
        Thread udpThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    udpSocket = new DatagramSocket(null);
                    udpSocket.setReuseAddress(true);
                    udpSocket.setBroadcast(true);
                    udpSocket.bind(new InetSocketAddress(NetUtils.DISCOVERY_PORT));
                    byte[] buf = new byte[4096];
                    while (running) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        udpSocket.receive(pkt);
                        String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                        handleUdpPacket(raw, pkt.getAddress(), pkt.getPort());
                    }
                } catch (Exception ignored) {}
            }
        }, "AlterDrop-UDP");
        udpThread.setDaemon(true);
        udpThread.start();
    }

    public void refreshDiscovery() {
        if (!running) return;
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    NetUtils.NetworkSnapshot snap = NetUtils.getLocalNetworkInfo();
                    JSONObject hello = getIdentityJson();
                    hello.put("magic", NetUtils.PROTOCOL_MAGIC);
                    hello.put("type", "HELLO");
                    hello.put("ts", System.currentTimeMillis());
                    byte[] bytes = hello.toString().getBytes(StandardCharsets.UTF_8);

                    DatagramSocket s = udpSocket;
                    if (s == null || s.isClosed()) return;
                    for (InetAddress target : snap.broadcastTargets) {
                        try {
                            s.send(new DatagramPacket(bytes, bytes.length, target, NetUtils.DISCOVERY_PORT));
                        } catch (Exception ignored) {}
                    }
                    for (PeerInfo p : peers.values()) {
                        if (p.ip != null) {
                            try {
                                s.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(p.ip), NetUtils.DISCOVERY_PORT));
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    private void handleUdpPacket(String raw, InetAddress addr, int remotePort) {
        try {
            JSONObject msg = new JSONObject(raw);
            if (!NetUtils.PROTOCOL_MAGIC.equals(msg.optString("magic"))) return;
            String remoteId = msg.optString("deviceId", "");
            if (remoteId.isEmpty() || remoteId.equals(store.getDeviceId())) return;

            String type = msg.optString("type", "");
            if ("PROBE".equals(type) || "HELLO".equals(type)) {
                JSONObject ack = getIdentityJson();
                ack.put("magic", NetUtils.PROTOCOL_MAGIC);
                ack.put("type", "ACK");
                ack.put("ts", System.currentTimeMillis());
                byte[] bytes = ack.toString().getBytes(StandardCharsets.UTF_8);
                if (udpSocket != null && !udpSocket.isClosed()) {
                    udpSocket.send(new DatagramPacket(bytes, bytes.length, addr, remotePort));
                }
            }

            PeerInfo info = new PeerInfo();
            info.deviceId = remoteId;
            info.deviceName = msg.optString("deviceName", "Computer");
            info.platform = msg.optString("platform", "windows");
            info.ip = addr.getHostAddress();
            info.httpPort = msg.optInt("httpPort", NetUtils.DEFAULT_HTTP_PORT);
            info.lastDiscoveredAt = System.currentTimeMillis();
            upsertDiscoveredPeer(info);
        } catch (Exception ignored) {}
    }

    private void upsertDiscoveredPeer(final PeerInfo incoming) {
        PeerInfo existing = peers.get(incoming.deviceId);
        WebSocketConn ws = wsByPeer.get(incoming.deviceId);
        boolean isConn = ws != null && ws.isOpen();
        if (existing != null) {
            incoming.manual = existing.manual;
        }
        incoming.connected = isConn;
        peers.put(incoming.deviceId, incoming);
        notifyPeersChanged();

        if (!isConn && !Boolean.TRUE.equals(connectingPeers.get(incoming.deviceId))) {
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    WebSocketConn current = wsByPeer.get(incoming.deviceId);
                    if (current == null || !current.isOpen()) {
                        connectOutboundWs(incoming);
                    }
                }
            }, 800, TimeUnit.MILLISECONDS);
        }
    }

    public JSONObject connectManualIp(String ip, int port) {
        JSONObject res = new JSONObject();
        try {
            URL url = new URL("http://" + ip.trim() + ":" + port + "/api/ping");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            if (conn.getResponseCode() != 200) {
                throw new IOException("HTTP " + conn.getResponseCode());
            }
            String body = readStreamString(conn.getInputStream());
            JSONObject info = new JSONObject(body);
            String id = info.optString("deviceId", "");
            if (id.isEmpty()) throw new IOException("Invalid AlterDrop response");
            if (id.equals(store.getDeviceId())) throw new IOException("That IP belongs to this phone");

            PeerInfo peer = new PeerInfo();
            peer.deviceId = id;
            peer.deviceName = info.optString("deviceName", ip);
            peer.platform = info.optString("platform", "windows");
            peer.ip = ip.trim();
            peer.httpPort = port;
            peer.manual = true;
            peer.lastDiscoveredAt = System.currentTimeMillis();
            peers.put(id, peer);
            connectOutboundWs(peer);
            res.put("ok", true);
            res.put("peer", peer.toJson());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void connectOutboundWs(final PeerInfo peer) {
        if (connectingPeers.putIfAbsent(peer.deviceId, Boolean.TRUE) != null) return;
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String qs = "/ws?deviceId=" + URLEncoder.encode(store.getDeviceId(), "UTF-8")
                            + "&deviceName=" + URLEncoder.encode(store.getDeviceName(), "UTF-8")
                            + "&platform=android&httpPort=" + actualHttpPort;
                    WebSocketConn.connectClient(peer.ip, peer.httpPort, qs, new WebSocketConn.Listener() {
                        @Override
                        public void onOpen(WebSocketConn conn) {
                            attachPeerSocket(peer.deviceId, conn, peer);
                            sendWsEnvelope(conn, "hello", getIdentityJson());
                        }

                        @Override
                        public void onMessage(WebSocketConn conn, String text) {
                            handleWsMessage(peer.deviceId, text);
                        }

                        @Override
                        public void onClose(WebSocketConn conn) {
                            cleanupSocket(peer.deviceId, conn);
                        }
                    });
                } catch (Exception ignored) {
                } finally {
                    connectingPeers.remove(peer.deviceId);
                }
            }
        });
    }

    private void attachPeerSocket(String deviceId, WebSocketConn conn, PeerInfo info) {
        WebSocketConn prev = wsByPeer.put(deviceId, conn);
        if (prev != null && prev != conn) {
            prev.close();
        }
        PeerInfo existing = peers.get(deviceId);
        PeerInfo merged = existing != null ? existing : info;
        merged.deviceId = deviceId;
        if (info.deviceName != null) merged.deviceName = info.deviceName;
        if (info.platform != null) merged.platform = info.platform;
        if (info.ip != null && !info.ip.isEmpty()) merged.ip = info.ip;
        if (info.httpPort > 0) merged.httpPort = info.httpPort;
        merged.connected = true;
        merged.lastDiscoveredAt = System.currentTimeMillis();
        peers.put(deviceId, merged);
        notifyPeersChanged();
        updateServiceNotification();
    }

    private void cleanupSocket(String deviceId, WebSocketConn conn) {
        if (wsByPeer.remove(deviceId, conn)) {
            PeerInfo p = peers.get(deviceId);
            if (p != null) {
                p.connected = false;
            }
            notifyPeersChanged();
            updateServiceNotification();
        }
    }

    private void pruneAndPing() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Map.Entry<String, WebSocketConn> e : wsByPeer.entrySet()) {
            WebSocketConn ws = e.getValue();
            if (!ws.isOpen() || now - ws.getLastSeenMs() > 16000) {
                ws.close();
                wsByPeer.remove(e.getKey(), ws);
                PeerInfo p = peers.get(e.getKey());
                if (p != null) p.connected = false;
                changed = true;
            } else {
                ws.sendPing();
            }
        }
        for (Map.Entry<String, PeerInfo> e : peers.entrySet()) {
            PeerInfo p = e.getValue();
            if (!p.connected && !p.manual && now - p.lastDiscoveredAt > 12000) {
                peers.remove(e.getKey());
                changed = true;
            }
        }
        if (changed) {
            notifyPeersChanged();
            updateServiceNotification();
        }
    }

    private void handleClientSocket(Socket sock) {
        try {
            sock.setSoTimeout(0);
            BufferedInputStream bis = new BufferedInputStream(sock.getInputStream(), CHUNK_SIZE);
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
            int state = 0;
            while (true) {
                int b = bis.read();
                if (b < 0) {
                    sock.close();
                    return;
                }
                headerBytes.write(b);
                if (state == 0 && b == '\r') state = 1;
                else if (state == 1 && b == '\n') state = 2;
                else if (state == 2 && b == '\r') state = 3;
                else if (state == 3 && b == '\n') break;
                else state = (b == '\r') ? 1 : 0;
                if (headerBytes.size() > 32768) {
                    sock.close();
                    return;
                }
            }

            String headerStr = headerBytes.toString("UTF-8");
            String[] lines = headerStr.split("\r\n");
            if (lines.length == 0) {
                sock.close();
                return;
            }
            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) {
                sock.close();
                return;
            }
            String method = reqLine[0].toUpperCase(Locale.US);
            String fullTarget = reqLine[1];
            String path = fullTarget;
            String queryStr = "";
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                queryStr = fullTarget.substring(qIdx + 1);
            }

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = lines[i].substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            if ("GET".equals(method) && "/api/ping".equals(path)) {
                JSONObject id = getIdentityJson();
                id.put("ok", true);
                id.put("protocolVersion", 2);
                writeHttpJson(sock.getOutputStream(), 200, id.toString());
                sock.close();
                return;
            }

            if ("GET".equals(method) && "/ws".equals(path)) {
                handleIncomingWsUpgrade(sock, bis, headers, queryStr);
                return;
            }

            if ("GET".equals(method) && path.startsWith("/api/upload-status/")) {
                String tid = URLDecoder.decode(path.substring("/api/upload-status/".length()), "UTF-8");
                File partFile = new File(getPartsDir(), sanitizeTransferId(tid) + ".part");
                JSONObject st = new JSONObject();
                st.put("exists", partFile.exists());
                st.put("receivedBytes", partFile.exists() ? partFile.length() : 0);
                writeHttpJson(sock.getOutputStream(), 200, st.toString());
                sock.close();
                return;
            }

            if ("POST".equals(method) && "/api/upload".equals(path)) {
                handleIncomingUpload(sock, bis, headers);
                sock.close();
                return;
            }

            if ("GET".equals(method) && path.startsWith("/api/pull/")) {
                String tid = URLDecoder.decode(path.substring("/api/pull/".length()), "UTF-8");
                handleOutgoingPull(sock, tid, headers, queryStr);
                sock.close();
                return;
            }

            if ("GET".equals(method) && "/api/speedtest".equals(path)) {
                handleSpeedTestDownload(sock, queryStr);
                sock.close();
                return;
            }

            if ("POST".equals(method) && "/api/speedtest".equals(path)) {
                handleSpeedTestUpload(sock, bis, headers);
                sock.close();
                return;
            }

            writeHttpJson(sock.getOutputStream(), 404, "{\"error\":\"Not found\"}");
            sock.close();
        } catch (Exception ignored) {
            try { sock.close(); } catch (Exception ignored2) {}
        }
    }

    private void handleSpeedTestDownload(Socket sock, String queryStr) throws IOException {
        Map<String, String> q = parseQuery(queryStr);
        long bytes = 16L * 1024L * 1024L;
        try {
            if (q.containsKey("bytes")) {
                bytes = Math.min(64L * 1024L * 1024L, Math.max(1024L * 1024L, Long.parseLong(q.get("bytes"))));
            }
        } catch (Exception ignored) {}

        OutputStream out = sock.getOutputStream();
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + bytes + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        byte[] chunk = new byte[65536];
        for (int i = 0; i < chunk.length; i++) chunk[i] = 0x61;
        long sent = 0;
        while (sent < bytes) {
            int n = (int) Math.min(chunk.length, bytes - sent);
            out.write(chunk, 0, n);
            sent += n;
        }
        out.flush();
    }

    private void handleSpeedTestUpload(Socket sock, InputStream bis, Map<String, String> headers) throws Exception {
        long len = -1;
        try {
            if (headers.containsKey("content-length")) len = Long.parseLong(headers.get("content-length"));
        } catch (Exception ignored) {}
        byte[] buf = new byte[65536];
        long got = 0;
        while (len < 0 || got < len) {
            int toRead = len < 0 ? buf.length : (int) Math.min(buf.length, len - got);
            int n = bis.read(buf, 0, toRead);
            if (n < 0) break;
            got += n;
        }
        writeHttpJson(sock.getOutputStream(), 200, "{\"ok\":true,\"receivedBytes\":" + got + "}");
    }

    public JSONObject runSpeedTest(String targetDeviceId) {
        JSONObject out = new JSONObject();
        try {
            PeerInfo peer = resolveTargetPeer(targetDeviceId);
            if (peer == null) throw new IOException("No PC connected on the same Wi-Fi yet");

            // 1. Ping
            long pingSum = 0;
            for (int i = 0; i < 3; i++) {
                long t0 = System.currentTimeMillis();
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + peer.ip + ":" + peer.httpPort + "/api/ping").openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                c.getResponseCode();
                c.disconnect();
                pingSum += Math.max(1, System.currentTimeMillis() - t0);
            }
            long pingMs = Math.max(1, pingSum / 3);

            // 2. Download from PC (16 MB)
            long testBytes = 16L * 1024L * 1024L;
            long dlStart = System.currentTimeMillis();
            HttpURLConnection dlConn = (HttpURLConnection) new URL(
                    "http://" + peer.ip + ":" + peer.httpPort + "/api/speedtest?bytes=" + testBytes).openConnection();
            dlConn.setConnectTimeout(3000);
            dlConn.setReadTimeout(15000);
            long got = 0;
            InputStream dlIn = dlConn.getInputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = dlIn.read(buf)) > 0) got += n;
            dlIn.close();
            dlConn.disconnect();
            double dlSecs = Math.max(0.01, (System.currentTimeMillis() - dlStart) / 1000.0);
            long downloadBps = (long) (got / dlSecs);

            // 3. Upload to PC (16 MB)
            long ulStart = System.currentTimeMillis();
            HttpURLConnection ulConn = (HttpURLConnection) new URL(
                    "http://" + peer.ip + ":" + peer.httpPort + "/api/speedtest").openConnection();
            ulConn.setConnectTimeout(3000);
            ulConn.setReadTimeout(15000);
            ulConn.setDoOutput(true);
            ulConn.setRequestMethod("POST");
            ulConn.setFixedLengthStreamingMode(testBytes);
            OutputStream ulOut = ulConn.getOutputStream();
            for (int i = 0; i < buf.length; i++) buf[i] = 0x62;
            long sent = 0;
            while (sent < testBytes) {
                int w = (int) Math.min(buf.length, testBytes - sent);
                ulOut.write(buf, 0, w);
                sent += w;
            }
            ulOut.flush();
            ulOut.close();
            ulConn.getResponseCode();
            ulConn.disconnect();
            double ulSecs = Math.max(0.01, (System.currentTimeMillis() - ulStart) / 1000.0);
            long uploadBps = (long) (sent / ulSecs);

            out.put("ok", true);
            out.put("peerName", peer.deviceName);
            out.put("pingMs", pingMs);
            out.put("downloadBps", downloadBps);
            out.put("uploadBps", uploadBps);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private void handleIncomingWsUpgrade(Socket sock, InputStream bis, Map<String, String> headers, String queryStr) throws Exception {
        Map<String, String> q = parseQuery(queryStr);
        String remoteIp = sock.getInetAddress().getHostAddress();
        String peerId = q.get("deviceId");
        String peerName = q.containsKey("deviceName") ? q.get("deviceName") : "Computer";
        String platform = q.containsKey("platform") ? q.get("platform") : "windows";
        int peerHttpPort = NetUtils.DEFAULT_HTTP_PORT;
        try {
            if (q.containsKey("httpPort")) peerHttpPort = Integer.parseInt(q.get("httpPort"));
        } catch (Exception ignored) {}

        final PeerInfo pInfo = new PeerInfo();
        pInfo.deviceId = peerId;
        pInfo.deviceName = peerName;
        pInfo.platform = platform;
        pInfo.ip = remoteIp;
        pInfo.httpPort = peerHttpPort;

        WebSocketConn.acceptServer(sock, bis, headers, new WebSocketConn.Listener() {
            String boundId = peerId;

            @Override
            public void onOpen(WebSocketConn conn) {
                if (boundId != null && !boundId.isEmpty() && !boundId.equals(store.getDeviceId())) {
                    attachPeerSocket(boundId, conn, pInfo);
                    sendWsEnvelope(conn, "hello", getIdentityJson());
                }
            }

            @Override
            public void onMessage(WebSocketConn conn, String text) {
                if (boundId == null || boundId.isEmpty()) {
                    try {
                        JSONObject env = new JSONObject(text);
                        if ("hello".equals(env.optString("event"))) {
                            JSONObject p = env.optJSONObject("payload");
                            if (p != null) {
                                boundId = p.optString("deviceId", "");
                                if (!boundId.isEmpty() && !boundId.equals(store.getDeviceId())) {
                                    pInfo.deviceId = boundId;
                                    pInfo.deviceName = p.optString("deviceName", "Computer");
                                    pInfo.platform = p.optString("platform", "windows");
                                    pInfo.httpPort = p.optInt("httpPort", NetUtils.DEFAULT_HTTP_PORT);
                                    attachPeerSocket(boundId, conn, pInfo);
                                    sendWsEnvelope(conn, "hello", getIdentityJson());
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                    return;
                }
                handleWsMessage(boundId, text);
            }

            @Override
            public void onClose(WebSocketConn conn) {
                if (boundId != null) cleanupSocket(boundId, conn);
            }
        });
    }

    private void handleWsMessage(String deviceId, String raw) {
        try {
            JSONObject env = new JSONObject(raw);
            String event = env.optString("event", "");
            JSONObject payload = env.optJSONObject("payload");
            if (payload == null) return;

            if ("hello".equals(event)) {
                PeerInfo p = peers.get(deviceId);
                if (p != null) {
                    p.deviceName = payload.optString("deviceName", p.deviceName);
                    p.platform = payload.optString("platform", p.platform);
                    p.httpPort = payload.optInt("httpPort", p.httpPort);
                    p.connected = true;
                    p.lastDiscoveredAt = System.currentTimeMillis();
                    notifyPeersChanged();
                }
                return;
            }

            if ("text".equals(event)) {
                JSONObject item = new JSONObject();
                item.put("id", payload.optString("id", UUID.randomUUID().toString()));
                item.put("kind", "text");
                item.put("direction", "in");
                item.put("text", payload.optString("text", ""));
                item.put("senderId", deviceId);
                PeerInfo p = peers.get(deviceId);
                item.put("senderName", payload.optString("senderName", p != null ? p.deviceName : "PC"));
                item.put("ts", payload.optLong("ts", System.currentTimeMillis()));

                store.upsertHistoryItem(item);
                emitEvent("item-added", item);
                if (store.isAutoCopyText() && eventListener != null) {
                    eventListener.onTextReceivedForClipboard(item.optString("text"));
                }
                postAlertNotification("Text from " + item.optString("senderName"), item.optString("text"), item.optString("text"));
                return;
            }

            if ("transfer-progress".equals(event)) {
                emitEvent("transfer-progress", payload);
                return;
            }

            if ("transfer-ack".equals(event)) {
                String tid = payload.optString("transferId", "");
                OutgoingEntry oe = outgoingPulls.remove(tid);
                if (oe != null) {
                    JSONObject item = new JSONObject();
                    item.put("id", tid);
                    item.put("kind", "file");
                    item.put("direction", "out");
                    item.put("name", oe.meta.name);
                    item.put("size", oe.meta.size);
                    item.put("receivedBytes", oe.meta.size);
                    item.put("uri", oe.uri.toString());
                    item.put("status", "done");
                    item.put("ts", oe.ts);
                    store.upsertHistoryItem(item);
                    emitEvent("transfer-complete", item);
                }
                return;
            }

            if ("transfer-complete".equals(event)) {
                String tid = payload.optString("transferId", "");
                String sha = payload.optString("sha256", "");
                if (!tid.isEmpty() && !sha.isEmpty()) {
                    pendingVerifications.put(tid, sha);
                }
            }
        } catch (Exception ignored) {}
    }

    private void handleIncomingUpload(Socket sock, InputStream bis, Map<String, String> headers) throws Exception {
        long contentLen = -1;
        try {
            if (headers.containsKey("content-length")) {
                contentLen = Long.parseLong(headers.get("content-length"));
            }
        } catch (Exception ignored) {}

        long totalExpected = -1;
        try {
            if (headers.containsKey("x-file-size")) {
                totalExpected = Long.parseLong(headers.get("x-file-size"));
            }
        } catch (Exception ignored) {}

        long reqOffset = 0;
        try {
            if (headers.containsKey("x-offset")) {
                reqOffset = Math.max(0, Long.parseLong(headers.get("x-offset")));
            }
        } catch (Exception ignored) {}

        String rawName = headers.get("x-file-name");
        String fileName = NetUtils.sanitizeFilename(rawName != null ? rawName : ("file_" + System.currentTimeMillis()));
        String transferId = headers.containsKey("x-transfer-id") ? headers.get("x-transfer-id") : UUID.randomUUID().toString();
        String senderId = headers.containsKey("x-sender-id") ? headers.get("x-sender-id") : "";
        String senderName = headers.containsKey("x-sender-name")
                ? URLDecoder.decode(headers.get("x-sender-name"), "UTF-8") : "PC";
        String expectedSha = headers.get("x-sha256");

        File partFile = new File(getPartsDir(), sanitizeTransferId(transferId) + ".part");
        boolean appendMode = reqOffset > 0 && partFile.exists() && partFile.length() >= reqOffset;
        long effectiveOffset = appendMode ? reqOffset : 0;

        if (appendMode && partFile.length() > effectiveOffset) {
            FileOutputStream trunc = new FileOutputStream(partFile, true);
            trunc.getChannel().truncate(effectiveOffset);
            trunc.close();
        }

        long displayTotal = totalExpected > 0 ? totalExpected : (contentLen >= 0 ? effectiveOffset + contentLen : 0);

        JSONObject startItem = new JSONObject();
        startItem.put("id", transferId);
        startItem.put("kind", "file");
        startItem.put("direction", "in");
        startItem.put("name", fileName);
        startItem.put("size", displayTotal);
        startItem.put("receivedBytes", effectiveOffset);
        startItem.put("status", "transferring");
        startItem.put("senderId", senderId);
        startItem.put("senderName", senderName);
        startItem.put("ts", System.currentTimeMillis());
        emitEvent("transfer-start", startItem);

        FileOutputStream partOut = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (appendMode && effectiveOffset > 0) {
                FileInputStream pre = new FileInputStream(partFile);
                byte[] pbuf = new byte[CHUNK_SIZE];
                long hashed = 0;
                while (hashed < effectiveOffset) {
                    int r = pre.read(pbuf, 0, (int) Math.min(pbuf.length, effectiveOffset - hashed));
                    if (r < 0) break;
                    md.update(pbuf, 0, r);
                    hashed += r;
                }
                pre.close();
            }

            partOut = new FileOutputStream(partFile, appendMode);
            byte[] buf = new byte[CHUNK_SIZE];
            long receivedDelta = 0;
            long startMs = System.currentTimeMillis();
            long lastEmit = 0;

            while (contentLen < 0 || receivedDelta < contentLen) {
                int toRead = contentLen < 0 ? buf.length : (int) Math.min(buf.length, contentLen - receivedDelta);
                int n = bis.read(buf, 0, toRead);
                if (n < 0) break;
                partOut.write(buf, 0, n);
                md.update(buf, 0, n);
                receivedDelta += n;

                long totalNow = effectiveOffset + receivedDelta;
                long now = System.currentTimeMillis();
                if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now;
                    double secs = Math.max(0.05, (now - startMs) / 1000.0);
                    JSONObject prog = new JSONObject();
                    prog.put("transferId", transferId);
                    prog.put("receivedBytes", totalNow);
                    prog.put("totalBytes", displayTotal > 0 ? displayTotal : totalNow);
                    prog.put("speedBps", (long) (receivedDelta / secs));
                    emitEvent("transfer-progress", prog);
                }
            }
            partOut.flush();
            partOut.close();
            partOut = null;

            long finalBytes = effectiveOffset + receivedDelta;
            if (contentLen >= 0 && receivedDelta < contentLen) {
                throw new IOException("Interrupted at " + finalBytes + " bytes (resumable)");
            }

            String actualSha = NetUtils.toHex(md.digest());
            String expected = expectedSha != null ? expectedSha : pendingVerifications.get(transferId);
            if (expected != null && !expected.equalsIgnoreCase(actualSha)) {
                partFile.delete();
                throw new IOException("Checksum mismatch");
            }

            Uri savedUri = commitPartFileToDestination(partFile, fileName);
            partFile.delete();

            double elapsed = Math.max(0.01, (System.currentTimeMillis() - startMs) / 1000.0);
            JSONObject done = new JSONObject(startItem.toString());
            done.put("size", finalBytes);
            done.put("receivedBytes", finalBytes);
            done.put("status", "done");
            done.put("uri", savedUri.toString());
            done.put("filePath", savedUri.toString());
            done.put("sha256", actualSha);
            done.put("speedBps", (long) (receivedDelta / elapsed));
            store.upsertHistoryItem(done);
            emitEvent("transfer-complete", done);
            postAlertNotification("Received " + fileName, "Saved to " + store.getSaveDirLabel(), null);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("transferId", transferId);
            resp.put("sha256", actualSha);
            writeHttpJson(sock.getOutputStream(), 200, resp.toString());
        } catch (Exception e) {
            if (partOut != null) {
                try { partOut.close(); } catch (Exception ignored) {}
            }
            try {
                JSONObject interrupted = new JSONObject(startItem.toString());
                interrupted.put("status", "interrupted");
                interrupted.put("receivedBytes", partFile.exists() ? partFile.length() : 0);
                interrupted.put("error", e.getMessage());
                store.upsertHistoryItem(interrupted);
            } catch (Exception ignored) {}
            JSONObject err = new JSONObject();
            try {
                err.put("transferId", transferId);
                err.put("message", e.getMessage());
                err.put("resumable", partFile.exists());
            } catch (Exception ignored) {}
            emitEvent("transfer-error", err);
            writeHttpJson(sock.getOutputStream(), 500, "{\"ok\":false}");
        }
    }

    private Uri commitPartFileToDestination(File partFile, String fileName) throws IOException {
        String mime = guessMime(fileName);
        String treeUriStr = store.getSaveTreeUri();
        if (treeUriStr != null && !treeUriStr.isEmpty()) {
            try {
                Uri treeUri = Uri.parse(treeUriStr);
                String docId = DocumentsContract.getTreeDocumentId(treeUri);
                Uri parentDoc = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                Uri created = DocumentsContract.createDocument(getContentResolver(), parentDoc, mime, fileName);
                if (created != null) {
                    copyFileToUri(partFile, created);
                    return created;
                }
            } catch (Exception ignored) {
                // Fall back cleanly to Downloads/AlterDrop if custom folder permission was revoked
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AlterDrop");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri savedUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (savedUri == null) throw new IOException("Could not create MediaStore entry");
            copyFileToUri(partFile, savedUri);
            ContentValues doneCv = new ContentValues();
            doneCv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(savedUri, doneCv, null, null);
            return savedUri;
        }

        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AlterDrop");
        if (!dir.exists()) dir.mkdirs();
        File target = resolveUniqueLegacyFile(dir, fileName);
        FileInputStream in = new FileInputStream(partFile);
        FileOutputStream out = new FileOutputStream(target);
        try {
            byte[] buf = new byte[CHUNK_SIZE];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            in.close();
            out.close();
        }
        return Uri.fromFile(target);
    }

    private void copyFileToUri(File src, Uri dest) throws IOException {
        FileInputStream in = new FileInputStream(src);
        OutputStream out = getContentResolver().openOutputStream(dest);
        if (out == null) {
            in.close();
            throw new IOException("Cannot open destination URI");
        }
        try {
            byte[] buf = new byte[CHUNK_SIZE];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            in.close();
            out.close();
        }
    }

    private void handleOutgoingPull(Socket sock, String transferId, Map<String, String> headers, String queryStr) throws Exception {
        OutgoingEntry entry = outgoingPulls.get(transferId);
        if (entry == null) {
            writeHttpJson(sock.getOutputStream(), 404, "{\"error\":\"Missing transfer\"}");
            return;
        }
        InputStream in = getContentResolver().openInputStream(entry.uri);
        if (in == null) {
            writeHttpJson(sock.getOutputStream(), 404, "{\"error\":\"Cannot read URI\"}");
            return;
        }

        long offset = 0;
        String rangeHdr = headers.get("range");
        if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
            try {
                String part = rangeHdr.substring(6).split("-")[0];
                offset = Math.max(0, Long.parseLong(part));
            } catch (Exception ignored) {}
        } else {
            Map<String, String> q = parseQuery(queryStr);
            if (q.containsKey("offset")) {
                try { offset = Math.max(0, Long.parseLong(q.get("offset"))); } catch (Exception ignored) {}
            }
        }
        if (entry.meta.size > 0 && offset >= entry.meta.size) offset = 0;

        if (offset > 0) {
            skipFully(in, offset);
        }

        long remaining = entry.meta.size >= 0 ? Math.max(0, entry.meta.size - offset) : -1;
        OutputStream out = sock.getOutputStream();
        StringBuilder hdr = new StringBuilder();
        hdr.append(offset > 0 ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(entry.meta.mime).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        if (remaining >= 0) {
            hdr.append("Content-Length: ").append(remaining).append("\r\n");
            if (offset > 0) {
                hdr.append("Content-Range: bytes ").append(offset).append("-")
                        .append(Math.max(offset, entry.meta.size - 1)).append("/").append(entry.meta.size).append("\r\n");
            }
        }
        hdr.append("X-File-Name: ").append(URLEncoder.encode(entry.meta.name, "UTF-8")).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));

        byte[] buf = new byte[CHUNK_SIZE];
        long sent = offset;
        long startMs = System.currentTimeMillis();
        long lastEmit = 0;
        AtomicBoolean cancelFlag = activeCancels.get(transferId);

        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new IOException("Cancelled");
                }
                out.write(buf, 0, n);
                sent += n;

                long now = System.currentTimeMillis();
                if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now;
                    double secs = Math.max(0.05, (now - startMs) / 1000.0);
                    JSONObject prog = new JSONObject();
                    prog.put("transferId", transferId);
                    prog.put("receivedBytes", sent);
                    prog.put("totalBytes", entry.meta.size > 0 ? entry.meta.size : sent);
                    prog.put("speedBps", (long) ((sent - offset) / secs));
                    emitEvent("transfer-progress", prog);
                }
            }
            out.flush();
            double elapsed = Math.max(0.01, (System.currentTimeMillis() - startMs) / 1000.0);
            JSONObject doneItem = new JSONObject();
            doneItem.put("id", transferId);
            doneItem.put("kind", "file");
            doneItem.put("direction", "out");
            doneItem.put("name", entry.meta.name);
            doneItem.put("size", sent);
            doneItem.put("receivedBytes", sent);
            doneItem.put("uri", entry.uri.toString());
            doneItem.put("status", "done");
            doneItem.put("speedBps", (long) ((sent - offset) / elapsed));
            doneItem.put("ts", entry.ts);
            store.upsertHistoryItem(doneItem);
            emitEvent("transfer-complete", doneItem);
        } finally {
            activeCancels.remove(transferId);
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    public JSONObject sendText(String text, String targetDeviceId) {
        JSONObject res = new JSONObject();
        try {
            if (text == null || text.trim().isEmpty()) {
                throw new IllegalArgumentException("Text cannot be empty");
            }
            JSONObject item = new JSONObject();
            item.put("id", UUID.randomUUID().toString());
            item.put("kind", "text");
            item.put("direction", "out");
            item.put("text", text);
            item.put("senderId", store.getDeviceId());
            item.put("senderName", store.getDeviceName());
            item.put("ts", System.currentTimeMillis());

            broadcastWs("text", item, targetDeviceId);
            store.upsertHistoryItem(item);
            emitEvent("item-added", item);
            res.put("ok", true);
            res.put("item", item);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public void sendFilesAsync(final List<Uri> uris, final String targetDeviceId) {
        final PeerInfo peer = resolveTargetPeer(targetDeviceId);
        if (peer == null) {
            JSONObject err = new JSONObject();
            try { err.put("message", "No computer connected on the same Wi-Fi yet"); } catch (Exception ignored) {}
            emitEvent("transfer-error", err);
            return;
        }
        for (final Uri uri : uris) {
            transferExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    sendSingleUri(uri, peer, null);
                }
            });
        }
    }

    public JSONObject resumeTransfer(final String transferId) {
        JSONObject res = new JSONObject();
        try {
            JSONArray hist = store.getHistory();
            JSONObject found = null;
            for (int i = 0; i < hist.length(); i++) {
                JSONObject o = hist.optJSONObject(i);
                if (o != null && transferId.equals(o.optString("id"))) {
                    found = o;
                    break;
                }
            }
            if (found != null && "out".equals(found.optString("direction")) && found.has("uri")) {
                final Uri uri = Uri.parse(found.optString("uri"));
                final PeerInfo peer = resolveTargetPeer("");
                if (peer == null) throw new IOException("No computer connected");
                transferExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendSingleUri(uri, peer, transferId);
                    }
                });
                res.put("ok", true);
                return res;
            }
            res.put("ok", false);
            res.put("error", "Ask sender to tap Resume or resend");
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void sendSingleUri(Uri uri, PeerInfo peer, String existingTransferId) {
        String transferId = existingTransferId != null ? existingTransferId : UUID.randomUUID().toString();
        NetUtils.UriMeta meta = NetUtils.queryUriMeta(getContentResolver(), uri);
        long ts = System.currentTimeMillis();
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        activeCancels.put(transferId, cancelFlag);

        long offset = 0;
        if (existingTransferId != null && meta.size > 0) {
            try {
                URL stUrl = new URL("http://" + peer.ip + ":" + peer.httpPort + "/api/upload-status/" + URLEncoder.encode(transferId, "UTF-8"));
                HttpURLConnection stConn = (HttpURLConnection) stUrl.openConnection();
                stConn.setConnectTimeout(1500);
                stConn.setReadTimeout(1500);
                if (stConn.getResponseCode() == 200) {
                    JSONObject st = new JSONObject(readStreamString(stConn.getInputStream()));
                    long rec = st.optLong("receivedBytes", 0);
                    if (st.optBoolean("exists") && rec > 0 && rec < meta.size) {
                        offset = rec;
                    }
                }
                stConn.disconnect();
            } catch (Exception ignored) {}
        }

        JSONObject item = new JSONObject();
        try {
            item.put("id", transferId);
            item.put("kind", "file");
            item.put("direction", "out");
            item.put("name", meta.name);
            item.put("size", Math.max(0, meta.size));
            item.put("receivedBytes", offset);
            item.put("uri", uri.toString());
            item.put("status", "transferring");
            item.put("ts", ts);
        } catch (Exception ignored) {}
        emitEvent("transfer-start", item);

        boolean directWorked = false;
        if (meta.size >= 0) {
            try {
                directWorked = tryDirectUpload(uri, meta, transferId, peer, item, cancelFlag, offset);
            } catch (Exception e) {
                if (cancelFlag.get()) {
                    try {
                        item.put("status", "interrupted");
                        store.upsertHistoryItem(item);
                    } catch (Exception ignored) {}
                    JSONObject err = new JSONObject();
                    try { err.put("transferId", transferId); err.put("message", "Paused / Cancelled"); } catch (Exception ignored) {}
                    emitEvent("transfer-error", err);
                    activeCancels.remove(transferId);
                    return;
                }
            }
        }

        if (!directWorked) {
            WebSocketConn ws = wsByPeer.get(peer.deviceId);
            if (ws == null || !ws.isOpen()) {
                activeCancels.remove(transferId);
                try {
                    item.put("status", "interrupted");
                    store.upsertHistoryItem(item);
                } catch (Exception ignored) {}
                JSONObject err = new JSONObject();
                try { err.put("transferId", transferId); err.put("message", "Lost connection to PC"); } catch (Exception ignored) {}
                emitEvent("transfer-error", err);
                return;
            }
            outgoingPulls.put(transferId, new OutgoingEntry(uri, meta, peer.deviceId, ts));
            JSONObject offer = new JSONObject();
            try {
                offer.put("transferId", transferId);
                offer.put("name", meta.name);
                offer.put("size", Math.max(0, meta.size));
                offer.put("mime", meta.mime);
                offer.put("senderId", store.getDeviceId());
                offer.put("senderName", store.getDeviceName());
                offer.put("ts", ts);
            } catch (Exception ignored) {}
            sendWsEnvelope(ws, "pull-offer", offer);
        } else {
            activeCancels.remove(transferId);
        }
    }

    private boolean tryDirectUpload(Uri uri, NetUtils.UriMeta meta, String transferId, PeerInfo peer,
                                    JSONObject startItem, AtomicBoolean cancelFlag, long offset) throws Exception {
        long remaining = Math.max(0, meta.size - offset);
        URL url = new URL("http://" + peer.ip + ":" + peer.httpPort + "/api/upload");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(750);
        conn.setReadTimeout(20000);
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setFixedLengthStreamingMode(remaining);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setRequestProperty("X-File-Name", URLEncoder.encode(meta.name, "UTF-8"));
        conn.setRequestProperty("X-File-Size", String.valueOf(meta.size));
        conn.setRequestProperty("X-Transfer-Id", transferId);
        conn.setRequestProperty("X-Offset", String.valueOf(offset));
        conn.setRequestProperty("X-Sender-Id", store.getDeviceId());
        conn.setRequestProperty("X-Sender-Name", URLEncoder.encode(store.getDeviceName(), "UTF-8"));

        conn.connect();
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Cannot read file");
        if (offset > 0) skipFully(in, offset);

        OutputStream out = conn.getOutputStream();
        byte[] buf = new byte[CHUNK_SIZE];
        long sentDelta = 0;
        long startMs = System.currentTimeMillis();
        long lastEmit = 0;

        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelFlag.get()) {
                    conn.disconnect();
                    throw new IOException("Cancelled");
                }
                out.write(buf, 0, n);
                sentDelta += n;
                long totalSent = offset + sentDelta;
                long now = System.currentTimeMillis();
                if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now;
                    double secs = Math.max(0.05, (now - startMs) / 1000.0);
                    JSONObject prog = new JSONObject();
                    prog.put("transferId", transferId);
                    prog.put("receivedBytes", totalSent);
                    prog.put("totalBytes", meta.size);
                    prog.put("speedBps", (long) (sentDelta / secs));
                    emitEvent("transfer-progress", prog);
                }
            }
            out.flush();
            out.close();

            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                double elapsed = Math.max(0.01, (System.currentTimeMillis() - startMs) / 1000.0);
                JSONObject done = new JSONObject(startItem.toString());
                done.put("status", "done");
                done.put("receivedBytes", meta.size);
                done.put("speedBps", (long) (sentDelta / elapsed));
                store.upsertHistoryItem(done);
                emitEvent("transfer-complete", done);
                return true;
            }
            return false;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            conn.disconnect();
        }
    }

    public void cancelTransfer(String transferId) {
        AtomicBoolean flag = activeCancels.get(transferId);
        if (flag != null) flag.set(true);
    }

    public PeerInfo resolveTargetPeer(String targetDeviceId) {
        if (targetDeviceId != null && !targetDeviceId.isEmpty()) {
            PeerInfo p = peers.get(targetDeviceId);
            if (p != null && p.connected) return p;
        }
        for (PeerInfo p : peers.values()) {
            if (p.connected) return p;
        }
        return null;
    }

    private void broadcastWs(String event, JSONObject payload, String targetDeviceId) throws IOException {
        if (targetDeviceId != null && !targetDeviceId.isEmpty()) {
            WebSocketConn ws = wsByPeer.get(targetDeviceId);
            if (ws == null || !ws.isOpen()) throw new IOException("Target device is not connected");
            sendWsEnvelope(ws, event, payload);
            return;
        }
        int sent = 0;
        for (WebSocketConn ws : wsByPeer.values()) {
            if (ws.isOpen()) {
                sendWsEnvelope(ws, event, payload);
                sent++;
            }
        }
        if (sent == 0) throw new IOException("No PC connected on the same Wi-Fi yet");
    }

    private void sendWsEnvelope(WebSocketConn ws, String event, JSONObject payload) {
        try {
            JSONObject env = new JSONObject();
            env.put("event", event);
            env.put("payload", payload);
            ws.sendText(env.toString());
        } catch (Exception ignored) {}
    }

    private void emitEvent(String type, JSONObject payload) {
        if (eventListener != null) {
            eventListener.onEvent(type, payload);
        }
    }

    private void notifyPeersChanged() {
        if (eventListener != null) {
            eventListener.onPeersChanged(getPeersJson());
        }
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long left = bytes;
        byte[] skipBuf = new byte[65536];
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped > 0) {
                left -= skipped;
            } else {
                int r = in.read(skipBuf, 0, (int) Math.min(skipBuf.length, left));
                if (r < 0) break;
                left -= r;
            }
        }
    }

    private static String sanitizeTransferId(String tid) {
        return String.valueOf(tid).replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private static String guessMime(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (lower.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private static File resolveUniqueLegacyFile(File dir, String rawName) {
        File candidate = new File(dir, rawName);
        if (!candidate.exists()) return candidate;
        int dot = rawName.lastIndexOf('.');
        String stem = dot > 0 ? rawName.substring(0, dot) : rawName;
        String ext = dot > 0 ? rawName.substring(dot) : "";
        int i = 1;
        while (candidate.exists()) {
            candidate = new File(dir, stem + " (" + i + ")" + ext);
            i++;
        }
        return candidate;
    }

    private static Map<String, String> parseQuery(String qs) {
        Map<String, String> map = new HashMap<>();
        if (qs == null || qs.isEmpty()) return map;
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    private static void writeHttpJson(OutputStream out, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String msg = code == 200 ? "OK" : code == 404 ? "Not Found" : "Error";
        String headers = "HTTP/1.1 " + code + " " + msg + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String readStreamString(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }
}
