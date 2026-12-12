package com.orsaymirror.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LocalMirrorServer {

    public static final int PORT = 8788;

    private static volatile LocalMirrorServer instance;

    public static synchronized LocalMirrorServer getInstance(Context ctx) {
        if (instance == null) {
            instance = new LocalMirrorServer(ctx.getApplicationContext());
        }
        return instance;
    }

    public static LocalMirrorServer getExisting() {
        return instance;
    }

    private static class MediaEntry {
        final Uri uri;
        final String mimeType;
        final String name;
        final long size;

        MediaEntry(Uri uri, String mimeType, String name, long size) {
            this.uri = uri;
            this.mimeType = mimeType;
            this.name = name;
            this.size = size;
        }
    }

    private final Context appContext;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private ServerSocket serverSocket;
    private volatile boolean running = false;

    private final Object frameLock = new Object();
    private byte[] latestFrame = null;
    private long frameSeq = 0;
    private long frameUpdatedMs = 0;
    private volatile int captureFps = 0;
    private volatile boolean mirroringActive = false;

    private final Object stateLock = new Object();
    private JSONObject tvState = null;
    private long tvLastSeenMs = 0;
    private String tvRemoteIp = "";
    private final List<JSONObject> commandQueue = new ArrayList<>();

    private long castSeq = 1;
    private String castMode = "idle";
    private String castMediaUrl = "";
    private String castCaption = "";
    private String castTitle = "";
    private String castText = "";
    private int castRotation = 0;
    private String castFitMode = "contain";
    private String castAspect = "16:9";

    private final Map<String, MediaEntry> mediaMap = new HashMap<>();
    private volatile String lastMediaRelUrl = "";
    private volatile String lastMediaName = "";

    private LocalMirrorServer(Context ctx) {
        this.appContext = ctx;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        Thread acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress("0.0.0.0", PORT));
                while (running && serverSocket != null && !serverSocket.isClosed()) {
                    final Socket sock = serverSocket.accept();
                    workers.execute(() -> handleClient(sock));
                }
            } catch (Exception ignored) {
            }
        }, "OrsayMirrorHttp");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Exception ignored) {
        }
        workers.shutdownNow();
    }

    public void setMirroringActive(boolean active, int fps) {
        this.mirroringActive = active;
        this.captureFps = fps;
    }

    public boolean isMirroringActive() {
        return mirroringActive;
    }

    public String getLastMediaFullUrl() {
        String rel = lastMediaRelUrl;
        if (rel == null || rel.isEmpty()) {
            return "";
        }
        return "http://" + getPhoneIp() + ":" + PORT + rel;
    }

    public String getLastMediaName() {
        return lastMediaName;
    }

    public void updateFrame(byte[] jpegBytes, int currentFps) {
        if (jpegBytes == null || jpegBytes.length == 0) {
            return;
        }
        synchronized (frameLock) {
            this.latestFrame = jpegBytes;
            this.frameSeq += 1;
            this.frameUpdatedMs = System.currentTimeMillis();
            this.captureFps = currentFps;
            frameLock.notifyAll();
        }
    }

    public void setCastState(String mode, String mediaUrl, String caption, String title, String text) {
        synchronized (stateLock) {
            this.castSeq += 1;
            this.castMode = mode != null ? mode : "idle";
            this.castMediaUrl = mediaUrl != null ? mediaUrl : "";
            this.castCaption = caption != null ? caption : "";
            this.castTitle = title != null ? title : "";
            this.castText = text != null ? text : "";
        }
    }

    public void enqueueCommand(String type) {
        if (type == null || type.isEmpty()) {
            return;
        }
        synchronized (stateLock) {
            try {
                JSONObject cmd = new JSONObject();
                cmd.put("type", type);
                cmd.put("ts", System.currentTimeMillis());
                commandQueue.add(cmd);
                if ("stop".equals(type)) {
                    this.castSeq += 1;
                    this.castMode = "idle";
                    this.castMediaUrl = "";
                    this.castText = "";
                }
            } catch (Exception ignored) {
            }
        }
    }

    public String registerMediaUri(Uri uri, String fallbackMime) {
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String name = "medya";
        long size = -1;
        String mime = appContext.getContentResolver().getType(uri);
        if (mime == null || mime.isEmpty()) {
            mime = fallbackMime != null ? fallbackMime : "application/octet-stream";
        }

        try (Cursor c = appContext.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nIdx >= 0 && c.getString(nIdx) != null) {
                    name = c.getString(nIdx);
                }
                int sIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sIdx >= 0 && !c.isNull(sIdx)) {
                    size = c.getLong(sIdx);
                }
            }
        } catch (Exception ignored) {
        }

        if (size <= 0) {
            try (AssetFileDescriptor afd = appContext.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (afd != null && afd.getLength() > 0) {
                    size = afd.getLength();
                }
            } catch (Exception ignored) {
            }
        }

        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            ext = name.substring(dot).toLowerCase(Locale.US).replaceAll("[^a-z0-9.]", "");
        }
        if (ext.isEmpty()) {
            ext = mime.contains("video") ? ".mp4" : ".jpg";
        }
        String key = id + ext;
        synchronized (mediaMap) {
            if (mediaMap.size() > 20) {
                mediaMap.clear();
            }
            mediaMap.put(key, new MediaEntry(uri, mime, name, size));
        }
        lastMediaRelUrl = "/media/" + key;
        lastMediaName = name;
        return lastMediaRelUrl;
    }

    public String getStatusJson() {
        String ip = getPhoneIp();
        String baseUrl = "http://" + ip + ":" + PORT;
        long now = System.currentTimeMillis();
        JSONObject out = new JSONObject();
        synchronized (stateLock) {
            boolean connected = tvLastSeenMs > 0 && (now - tvLastSeenMs) < 5000;
            try {
                out.put("ok", true);
                out.put("phoneIp", ip);
                out.put("serverUrl", baseUrl);
                out.put("mirroring", mirroringActive);
                out.put("fps", captureFps);
                out.put("frameSeq", frameSeq);
                out.put("tvConnected", connected);
                out.put("tvIp", tvRemoteIp);
                out.put("tvState", tvState != null ? tvState : JSONObject.NULL);
                out.put("cast", buildCastJsonLocked());
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private JSONObject buildCastJsonLocked() {
        JSONObject c = new JSONObject();
        try {
            c.put("seq", castSeq);
            c.put("mode", castMode);
            c.put("mediaUrl", castMediaUrl);
            c.put("caption", castCaption);
            c.put("title", castTitle);
            c.put("text", castText);
            c.put("rotation", castRotation);
            c.put("fitMode", castFitMode);
            c.put("aspect", castAspect);
        } catch (Exception ignored) {
        }
        return c;
    }

    public static String getPhoneIp() {
        String fallback = "";
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null) {
                            if (ip.startsWith("192.168.")) {
                                return ip;
                            }
                            if (fallback.isEmpty()) {
                                fallback = ip;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback.isEmpty() ? "127.0.0.1" : fallback;
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            InputStream is = sock.getInputStream();
            OutputStream os = sock.getOutputStream();

            String rawHeader = readHeaderBlock(is);
            if (rawHeader == null || rawHeader.isEmpty()) {
                sock.close();
                return;
            }

            String[] headerLines = rawHeader.split("\r\n");
            String[] reqParts = headerLines[0].split(" ");
            if (reqParts.length < 2) {
                sock.close();
                return;
            }

            String method = reqParts[0].toUpperCase(Locale.US);
            String fullUrl = reqParts[1];
            String path = fullUrl;
            int qIdx = fullUrl.indexOf('?');
            if (qIdx >= 0) {
                path = fullUrl.substring(0, qIdx);
            }

            int contentLength = 0;
            String rangeHeader = null;
            for (int i = 1; i < headerLines.length; i++) {
                int c = headerLines[i].indexOf(':');
                if (c > 0) {
                    String k = headerLines[i].substring(0, c).trim().toLowerCase(Locale.US);
                    String v = headerLines[i].substring(c + 1).trim();
                    if ("content-length".equals(k)) {
                        try {
                            contentLength = Integer.parseInt(v);
                        } catch (NumberFormatException ignored) {
                        }
                    } else if ("range".equals(k)) {
                        rangeHeader = v;
                    }
                }
            }

            String bodyText = "";
            if (contentLength > 0 && contentLength <= 1024 * 1024) {
                byte[] bodyBytes = readExact(is, contentLength);
                bodyText = new String(bodyBytes, StandardCharsets.UTF_8);
            }

            String remoteIp = sock.getInetAddress() != null ? sock.getInetAddress().getHostAddress() : "";
            routeRequest(os, sock, method, path, bodyText, rangeHeader, remoteIp);
            os.flush();
        } catch (Exception ignored) {
        } finally {
            try {
                sock.close();
            } catch (Exception ignored2) {
            }
        }
    }

    private void routeRequest(OutputStream os, Socket sock, String method, String path,
                              String bodyText, String rangeHeader, String remoteIp) throws IOException {
        if ("OPTIONS".equals(method)) {
            writeResponse(os, 204, "No Content", "text/plain", new byte[0]);
            return;
        }

        String primaryUrl = "http://" + getPhoneIp() + ":" + PORT;

        if ("GET".equals(method) && "/api/ping".equals(path)) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("ok", true);
                obj.put("service", "OrsayMirrorPhone");
                obj.put("version", "1.0.0");
                obj.put("primaryUrl", primaryUrl);
                JSONArray urls = new JSONArray();
                urls.put(primaryUrl);
                obj.put("urls", urls);
            } catch (Exception ignored) {
            }
            writeJson(os, 200, obj.toString());
            return;
        }

        if ("GET".equals(method) && "/api/status".equals(path)) {
            writeJson(os, 200, getStatusJson());
            return;
        }

        if ("POST".equals(method) && "/api/tv/heartbeat".equals(path)) {
            JSONObject resp = new JSONObject();
            synchronized (stateLock) {
                tvLastSeenMs = System.currentTimeMillis();
                if (remoteIp != null && !remoteIp.isEmpty()) {
                    tvRemoteIp = remoteIp;
                }
                if (bodyText != null && !bodyText.isEmpty()) {
                    try {
                        tvState = new JSONObject(bodyText);
                    } catch (Exception ignored) {
                    }
                }
                JSONArray cmds = new JSONArray(commandQueue);
                commandQueue.clear();
                try {
                    resp.put("ok", true);
                    JSONObject srv = new JSONObject();
                    srv.put("primaryUrl", primaryUrl);
                    resp.put("server", srv);
                    resp.put("cast", buildCastJsonLocked());
                    resp.put("commands", cmds);
                } catch (Exception ignored) {
                }
            }
            writeJson(os, 200, resp.toString());
            return;
        }

        if ("GET".equals(method) && ("/api/frame.jpg".equals(path) || "/shot.jpg".equals(path))) {
            byte[] frame;
            synchronized (frameLock) {
                frame = latestFrame;
            }
            if (frame == null || frame.length == 0) {
                writeResponse(os, 404, "Not Found", "text/plain", "No frame".getBytes(StandardCharsets.UTF_8));
                return;
            }
            writeResponse(os, 200, "OK", "image/jpeg", frame);
            return;
        }

        if ("GET".equals(method) && ("/api/stream.mjpeg".equals(path) || "/stream.mjpeg".equals(path))) {
            serveMjpegStream(os, sock);
            return;
        }

        if ("GET".equals(method) && path.startsWith("/media/")) {
            String key = path.substring(7);
            MediaEntry entry;
            synchronized (mediaMap) {
                entry = mediaMap.get(key);
            }
            if (entry == null) {
                writeResponse(os, 404, "Not Found", "text/plain", "Media not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            serveMediaEntry(os, entry, rangeHeader);
            return;
        }

        writeResponse(os, 404, "Not Found", "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
    }

    private void serveMjpegStream(OutputStream os, Socket sock) throws IOException {
        sock.setSoTimeout(0);
        String hdr =
            "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n";
        os.write(hdr.getBytes(StandardCharsets.US_ASCII));
        os.flush();

        long lastSeq = -1;
        while (running && !sock.isClosed()) {
            byte[] frame;
            synchronized (frameLock) {
                while (running && frameSeq == lastSeq) {
                    try {
                        frameLock.wait(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                lastSeq = frameSeq;
                frame = latestFrame;
            }
            if (frame != null && frame.length > 0) {
                String partHdr =
                    "--frame\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: " + frame.length + "\r\n\r\n";
                os.write(partHdr.getBytes(StandardCharsets.US_ASCII));
                os.write(frame);
                os.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
            }
        }
    }

    private void serveMediaEntry(OutputStream os, MediaEntry entry, String rangeHeader) throws IOException {
        long total = entry.size;
        if (total <= 0) {
            try (InputStream is = appContext.getContentResolver().openInputStream(entry.uri)) {
                if (is == null) {
                    writeResponse(os, 404, "Not Found", "text/plain", new byte[0]);
                    return;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                writeResponse(os, 200, "OK", entry.mimeType, bos.toByteArray());
                return;
            }
        }

        long start = 0;
        long end = total - 1;
        boolean isPartial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String s1 = spec.substring(0, dash).trim();
                String s2 = spec.substring(dash + 1).trim();
                try {
                    if (!s1.isEmpty()) {
                        start = Long.parseLong(s1);
                    }
                    if (!s2.isEmpty()) {
                        end = Long.parseLong(s2);
                    }
                    if (end >= total) {
                        end = total - 1;
                    }
                    if (start <= end && start >= 0) {
                        isPartial = true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        long contentLen = (end - start) + 1;
        StringBuilder sb = new StringBuilder();
        if (isPartial) {
            sb.append("HTTP/1.1 206 Partial Content\r\n");
            sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n");
        } else {
            sb.append("HTTP/1.1 200 OK\r\n");
        }
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Content-Type: ").append(entry.mimeType).append("\r\n");
        sb.append("Content-Length: ").append(contentLen).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Connection: close\r\n\r\n");
        os.write(sb.toString().getBytes(StandardCharsets.US_ASCII));

        try (ParcelFileDescriptor pfd = appContext.getContentResolver().openFileDescriptor(entry.uri, "r")) {
            if (pfd != null) {
                try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                    if (start > 0) {
                        try {
                            fis.getChannel().position(start);
                        } catch (Exception chErr) {
                            long skipped = 0;
                            while (skipped < start) {
                                long s = fis.skip(start - skipped);
                                if (s <= 0) { break; }
                                skipped += s;
                            }
                        }
                    }
                    byte[] buf = new byte[32768];
                    long remaining = contentLen;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int n = fis.read(buf, 0, toRead);
                        if (n <= 0) { break; }
                        os.write(buf, 0, n);
                        remaining -= n;
                    }
                }
            }
        }
        os.flush();
    }

    private void writeJson(OutputStream os, int code, String json) throws IOException {
        writeResponse(os, code, code == 200 ? "OK" : "Error", "application/json; charset=utf-8",
            json.getBytes(StandardCharsets.UTF_8));
    }

    private void writeResponse(OutputStream os, int code, String reason, String contentType, byte[] body) throws IOException {
        String hdr =
            "HTTP/1.1 " + code + " " + reason + "\r\n" +
            "Content-Type: " + contentType + "\r\n" +
            "Content-Length: " + body.length + "\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, X-Requested-With\r\n" +
            "Connection: close\r\n\r\n";
        os.write(hdr.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) {
            os.write(body);
        }
        os.flush();
    }

    private String readHeaderBlock(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while (bos.size() < 32768 && (b = is.read()) != -1) {
            bos.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                break;
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
        return bos.toString("UTF-8");
    }

    private byte[] readExact(InputStream is, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = is.read(buf, off, len - off);
            if (n < 0) { break; }
            off += n;
        }
        return buf;
    }
}
