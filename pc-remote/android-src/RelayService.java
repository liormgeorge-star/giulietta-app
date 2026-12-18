package com.liorg.pcremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * "Home server" mode: runs on a phone that stays at home, on the home Wi-Fi and on Tailscale.
 * It answers one signed request, POST /wake, by sending the Wake-on-LAN packet on the home
 * network. Same protocol as the PC agent (v3): key derived from the pairing code with
 * PBKDF2-SHA256, HMAC-signed request with timestamp and one-time nonce, signed response.
 * Only private addresses (home network, Tailscale 100.64.0.0/10) are served.
 */
public class RelayService extends Service {
    static final String PREFS = "pcremote.relay";
    static final int PORT = 8766;
    private static final String CHANNEL = "relay";
    private static final long SKEW_MS = 120000;

    private volatile boolean running;
    private ServerSocket server;
    private byte[] macKey;
    private String mac = "", pcIp = "";
    private final Map<String, Long> nonces = new HashMap<>();
    private final Map<String, long[]> fails = new HashMap<>(); // ip -> {count, firstMs, untilMs}

    static boolean isEnabled(Context c) { return c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("enabled", false); }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startInForeground();
        if (!running) {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String token = p.getString("token", ""), salt = p.getString("salt", "");
            mac = p.getString("mac", ""); pcIp = p.getString("ip", "");
            if (token.isEmpty() || salt.isEmpty() || mac.isEmpty()) { stopSelf(); return START_NOT_STICKY; }
            running = true;
            new Thread(() -> {
                try {
                    macKey = hmac(pbkdf2(token.getBytes(StandardCharsets.UTF_8),
                        ("pcremote-v3:" + salt).getBytes(StandardCharsets.UTF_8), 100000), "mac".getBytes(StandardCharsets.UTF_8));
                    serve();
                } catch (Exception e) { running = false; }
            }, "relay").start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "שרת בית", NotificationManager.IMPORTANCE_MIN));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification n = b.setContentTitle("שלט מחשב · שרת בית")
            .setContentText("מוכן להדליק את המחשב מבחוץ")
            .setSmallIcon(android.R.drawable.ic_lock_power_off)
            .setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);
    }

    private void serve() throws Exception {
        server = new ServerSocket(PORT);
        while (running) {
            final Socket s;
            try { s = server.accept(); } catch (Exception e) { if (running) continue; else break; }
            new Thread(() -> handle(s)).start();
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(5000);
            InetAddress from = s.getInetAddress();
            String ip = from.getHostAddress();
            if (!isPrivate(from)) { s.close(); return; }
            InputStream in = s.getInputStream();
            String head = readHead(in);
            if (head == null) { s.close(); return; }
            String[] lines = head.split("\r\n");
            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) { s.close(); return; }
            String method = reqLine[0], path = reqLine[1];
            Map<String, String> h = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) h.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
            }
            int len = 0;
            try { String cl = h.get("content-length"); len = cl == null ? 0 : Integer.parseInt(cl); } catch (NumberFormatException ignored) { }
            if (len > 4096) { reply(s, 413, "{\"ok\":false}", null); return; }
            byte[] bodyBytes = new byte[len];
            int got = 0;
            while (got < len) { int n = in.read(bodyBytes, got, len - got); if (n < 0) break; got += n; }
            String body = new String(bodyBytes, 0, got, StandardCharsets.UTF_8);

            if ("GET".equals(method) && "/ping".equals(path)) { reply(s, 200, "{\"ok\":true,\"relay\":true,\"t\":" + System.currentTimeMillis() + "}", null); return; }
            if (locked(ip)) { reply(s, 429, "{\"ok\":false,\"error\":\"locked\"}", null); return; }
            String nonce = verify(method, path, h.get("x-ts"), h.get("x-nonce"), h.get("x-sig"), body);
            if (nonce == null) { fail(ip); reply(s, 401, "{\"ok\":false,\"error\":\"bad-auth\"}", null); return; }
            if ("POST".equals(method) && "/wake".equals(path)) {
                int sent = PcRemotePlugin.sendMagicPacket(mac, pcIp);
                reply(s, 200, "{\"ok\":" + (sent > 0) + ",\"sent\":" + sent + "}", nonce);
            } else {
                reply(s, 404, "{\"ok\":false,\"error\":\"not-found\"}", nonce);
            }
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
            prev3 = prev2; prev2 = prev1; prev1 = b;
            if (buf.size() > 8192) return null;
        }
        return buf.toString("UTF-8");
    }

    private synchronized String verify(String method, String path, String ts, String nonce, String sig, String body) throws Exception {
        if (ts == null || nonce == null || sig == null) return null;
        if (!ts.matches("^\\d{10,16}$") || !nonce.matches("^[0-9a-f]{32}$") || !sig.matches("^[0-9a-f]{64}$")) return null;
        long now = System.currentTimeMillis();
        if (Math.abs(now - Long.parseLong(ts)) > SKEW_MS) return null;
        if (nonces.containsKey(nonce)) return null;
        String expect = hex(hmac(macKey, (method + "\n" + path + "\n" + ts + "\n" + nonce + "\n" + body).getBytes(StandardCharsets.UTF_8)));
        if (!constantTimeEquals(expect, sig)) return null;
        nonces.put(nonce, now);
        if (nonces.size() > 2000) {
            Iterator<Map.Entry<String, Long>> it = nonces.entrySet().iterator();
            while (it.hasNext()) if (now - it.next().getValue() > 2 * SKEW_MS) it.remove();
        }
        return nonce;
    }

    private synchronized boolean locked(String ip) {
        long[] f = fails.get(ip);
        return f != null && f[2] > System.currentTimeMillis();
    }

    private synchronized void fail(String ip) {
        long now = System.currentTimeMillis();
        long[] f = fails.get(ip);
        if (f == null || now - f[1] > 600000) f = new long[] {0, now, 0};
        f[0]++;
        if (f[0] >= 8) f[2] = now + 900000;
        fails.put(ip, f);
    }

    private void reply(Socket s, int code, String text, String nonce) throws Exception {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK" : " Error").append("\r\n");
        sb.append("Content-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\n");
        if (nonce != null) {
            String sig = hex(hmac(macKey, ("resp\n" + nonce + "\n" + code + "\n" + text).getBytes(StandardCharsets.UTF_8)));
            sb.append("X-Sig: ").append(sig).append("\r\n");
        }
        sb.append("Content-Length: ").append(body.length).append("\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
        s.close();
    }

    static boolean isPrivate(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length != 4) return a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress();
        int o0 = b[0] & 0xff, o1 = b[1] & 0xff;
        return o0 == 10 || (o0 == 172 && o1 >= 16 && o1 <= 31) || (o0 == 192 && o1 == 168)
            || (o0 == 100 && o1 >= 64 && o1 <= 127) || o0 == 127;
    }

    static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    /** PBKDF2-HMAC-SHA256, 32-byte output (one block), written out so it works on every Android version. */
    static byte[] pbkdf2(byte[] password, byte[] salt, int iterations) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(password, "HmacSHA256"));
        byte[] block = new byte[salt.length + 4];
        System.arraycopy(salt, 0, block, 0, salt.length);
        block[salt.length + 3] = 1;
        byte[] u = m.doFinal(block);
        byte[] out = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = m.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return out;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int d = 0;
        for (int i = 0; i < a.length(); i++) d |= a.charAt(i) ^ b.charAt(i);
        return d == 0;
    }
}
