package com.alterdrop.app;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class NetUtils {
    public static final int DISCOVERY_PORT = 45454;
    public static final int DEFAULT_HTTP_PORT = 45455;
    public static final String MULTICAST_ADDR = "239.255.45.45";
    public static final String PROTOCOL_MAGIC = "ALTERDROP_V1";

    public static class NetworkSnapshot {
        public final List<JSONObject> interfaces = new ArrayList<>();
        public final Set<InetAddress> broadcastTargets = new LinkedHashSet<>();
        public final Set<String> localIps = new LinkedHashSet<>();
    }

    public static NetworkSnapshot getLocalNetworkInfo() {
        NetworkSnapshot snap = new NetworkSnapshot();
        try {
            snap.broadcastTargets.add(InetAddress.getByName("255.255.255.255"));
            snap.broadcastTargets.add(InetAddress.getByName(MULTICAST_ADDR));
        } catch (Exception ignored) {}

        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null) continue;
                    snap.localIps.add(ip);
                    try {
                        JSONObject item = new JSONObject();
                        item.put("name", nif.getName());
                        item.put("address", ip);
                        snap.interfaces.add(item);
                    } catch (Exception ignored) {}

                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null) {
                        snap.broadcastTargets.add(bcast);
                    }
                    // Also probe .1 gateway / hotspot host if prefix is typical /24
                    int lastDot = ip.lastIndexOf('.');
                    if (lastDot > 0) {
                        String gw = ip.substring(0, lastDot + 1) + "1";
                        try {
                            if (!gw.equals(ip)) {
                                snap.broadcastTargets.add(InetAddress.getByName(gw));
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        return snap;
    }

    public static JSONArray interfacesToJson(NetworkSnapshot snap) {
        JSONArray arr = new JSONArray();
        for (JSONObject o : snap.interfaces) arr.put(o);
        return arr;
    }

    public static String sanitizeFilename(String rawName) {
        String decoded = rawName == null ? "" : rawName;
        try {
            decoded = URLDecoder.decode(decoded, "UTF-8");
        } catch (Exception ignored) {}
        int slash = Math.max(decoded.lastIndexOf('/'), decoded.lastIndexOf('\\'));
        if (slash >= 0) decoded = decoded.substring(slash + 1);
        decoded = decoded.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1f]", "_").trim();
        if (decoded.isEmpty() || ".".equals(decoded) || "..".equals(decoded)) {
            return "file_" + System.currentTimeMillis();
        }
        return decoded;
    }

    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static class UriMeta {
        public final String name;
        public final long size;
        public final String mime;

        public UriMeta(String name, long size, String mime) {
            this.name = name;
            this.size = size;
            this.mime = mime;
        }
    }

    public static UriMeta queryUriMeta(ContentResolver cr, Uri uri) {
        String name = null;
        long size = -1;
        String mime = cr.getType(uri);
        if (mime == null) mime = "application/octet-stream";

        Cursor cursor = null;
        try {
            cursor = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0) name = cursor.getString(nameIdx);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }

        if (name == null || name.trim().isEmpty()) {
            String last = uri.getLastPathSegment();
            name = last != null ? last : ("file_" + System.currentTimeMillis());
        }
        return new UriMeta(sanitizeFilename(name), size, mime);
    }
}
