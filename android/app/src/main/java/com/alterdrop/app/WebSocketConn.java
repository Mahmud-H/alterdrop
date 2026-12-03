package com.alterdrop.app;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;

public class WebSocketConn {
    public interface Listener {
        void onOpen(WebSocketConn conn);
        void onMessage(WebSocketConn conn, String text);
        void onClose(WebSocketConn conn);
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RNG = new SecureRandom();

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final boolean isClient;
    private final Listener listener;
    private volatile boolean closed = false;
    private volatile long lastSeenMs = System.currentTimeMillis();

    private WebSocketConn(Socket socket, InputStream in, OutputStream out, boolean isClient, Listener listener) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.isClient = isClient;
        this.listener = listener;
    }

    public static WebSocketConn acceptServer(Socket sock, InputStream in, Map<String, String> headers, Listener listener) throws Exception {
        String key = headers.get("sec-websocket-key");
        if (key == null) throw new IOException("Missing Sec-WebSocket-Key");

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key.trim() + WS_GUID).getBytes(StandardCharsets.UTF_8));
        String accept = Base64.encodeToString(digest, Base64.NO_WRAP);

        OutputStream out = sock.getOutputStream();
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        WebSocketConn conn = new WebSocketConn(sock, in, out, false, listener);
        conn.startReader();
        return conn;
    }

    public static WebSocketConn connectClient(String host, int port, String pathAndQuery, Listener listener) throws Exception {
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 2500);
        sock.setSoTimeout(0);

        byte[] nonce = new byte[16];
        RNG.nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);

        OutputStream out = sock.getOutputStream();
        String req = "GET " + pathAndQuery + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        InputStream in = sock.getInputStream();
        String headerBlock = readHeadersBlock(in);
        if (!headerBlock.toLowerCase(Locale.US).contains("101")) {
            sock.close();
            throw new IOException("WebSocket upgrade failed: " + headerBlock);
        }

        WebSocketConn conn = new WebSocketConn(sock, in, out, true, listener);
        conn.startReader();
        return conn;
    }

    private static String readHeadersBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("EOF reading handshake");
            buf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
            if (buf.size() > 16384) throw new IOException("Handshake too large");
        }
        return buf.toString("UTF-8");
    }

    private void startReader() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                listener.onOpen(WebSocketConn.this);
                DataInputStream dis = new DataInputStream(in);
                ByteArrayOutputStream fragBuf = new ByteArrayOutputStream();
                int fragOpcode = -1;

                while (!closed) {
                    int b0 = dis.read();
                    if (b0 < 0) break;
                    int b1 = dis.read();
                    if (b1 < 0) break;

                    boolean fin = (b0 & 0x80) != 0;
                    int opcode = b0 & 0x0F;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;

                    if (len == 126) {
                        len = dis.readUnsignedShort();
                    } else if (len == 127) {
                        len = dis.readLong();
                    }
                    if (len < 0 || len > 16 * 1024 * 1024) {
                        break;
                    }

                    byte[] mask = new byte[4];
                    if (masked) dis.readFully(mask);

                    byte[] payload = new byte[(int) len];
                    dis.readFully(payload);
                    if (masked) {
                        for (int i = 0; i < payload.length; i++) {
                            payload[i] ^= mask[i % 4];
                        }
                    }

                    lastSeenMs = System.currentTimeMillis();

                    if (opcode == 0x8) { // Close
                        break;
                    } else if (opcode == 0x9) { // Ping
                        sendFrame(0xA, payload);
                    } else if (opcode == 0xA) { // Pong
                        // Heartbeat acknowledged
                    } else if (opcode == 0x1 || opcode == 0x0) {
                        if (opcode == 0x1) {
                            fragBuf.reset();
                            fragOpcode = 0x1;
                        }
                        if (fragOpcode == 0x1) {
                            fragBuf.write(payload);
                            if (fin) {
                                String msg = fragBuf.toString("UTF-8");
                                fragBuf.reset();
                                fragOpcode = -1;
                                listener.onMessage(WebSocketConn.this, msg);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                close();
            }
            }
        }, "AlterDrop-WS");
        t.setDaemon(true);
        t.start();
    }

    public boolean isOpen() {
        return !closed && !socket.isClosed();
    }

    public long getLastSeenMs() {
        return lastSeenMs;
    }

    public String getRemoteIp() {
        try {
            return socket.getInetAddress().getHostAddress();
        } catch (Exception e) {
            return "";
        }
    }

    public void sendText(String text) {
        if (closed) return;
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        try {
            sendFrame(0x1, data);
        } catch (Exception e) {
            close();
        }
    }

    public void sendPing() {
        if (closed) return;
        try {
            sendFrame(0x9, new byte[0]);
        } catch (Exception e) {
            close();
        }
    }

    private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed) return;
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | (opcode & 0x0F));
        int maskBit = isClient ? 0x80 : 0x00;

        if (payload.length <= 125) {
            frame.write(maskBit | payload.length);
        } else if (payload.length <= 65535) {
            frame.write(maskBit | 126);
            frame.write((payload.length >> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(maskBit | 127);
            long l = payload.length;
            for (int i = 7; i >= 0; i--) {
                frame.write((int) ((l >> (8 * i)) & 0xFF));
            }
        }

        if (isClient) {
            byte[] mask = new byte[4];
            RNG.nextBytes(mask);
            frame.write(mask);
            byte[] masked = new byte[payload.length];
            for (int i = 0; i < payload.length; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
            frame.write(masked);
        } else {
            frame.write(payload);
        }

        out.write(frame.toByteArray());
        out.flush();
    }

    public void close() {
        if (closed) return;
        closed = true;
        try { socket.close(); } catch (Exception ignored) {}
        listener.onClose(this);
    }
}
