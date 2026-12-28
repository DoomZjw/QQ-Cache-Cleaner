package com.qqcache.cleaner;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/** Localhost-only server: WebView assets + SQLite-backed paginated cache/lock/delete/preview/video/debug APIs. */
final class LocalServer {
    private final Context ctx;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final String token;
    private volatile boolean running = true;

    LocalServer(Context ctx) throws Exception {
        this.ctx = ctx.getApplicationContext();
        this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        byte[] t = new byte[16]; new SecureRandom().nextBytes(t);
        StringBuilder sb = new StringBuilder();
        for (byte b : t) sb.append(String.format("%02x", b & 0xff));
        this.token = sb.toString();
        Thread th = new Thread(this::acceptLoop, "qqcache-http"); th.setDaemon(true); th.start();
    }

    String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/?t=" + token; }
    void stop() { running = false; try { server.close(); } catch (Exception e) {} pool.shutdownNow(); }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setSoTimeout(30000);
                pool.execute(() -> handle(s));
            } catch (Exception e) { if (!running) break; }
        }
    }

    private static String mime(String name) {
        String l = name.toLowerCase(Locale.US);
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (l.endsWith(".json")) return "application/json; charset=utf-8";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".mp4")) return "video/mp4";
        return "application/octet-stream";
    }

    private static String sniffMime(byte[] b) {
        if (b == null || b.length < 4) return "application/octet-stream";
        int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
        if (b0 == 0xFF && b1 == 0xD8) return "image/jpeg";
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return "image/png";
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46) return "image/gif";
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 && b.length >= 12
                && b[8] == (byte) 'W' && b[9] == (byte) 'E' && b[10] == (byte) 'B' && b[11] == (byte) 'P') return "image/webp";
        if (b0 == 0x42 && b1 == 0x4D) return "image/bmp";
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return "video/mp4";
        return "application/octet-stream";
    }

    private static void sendHeaders(OutputStream os, int code, String ctype, long contentLen, String extraHeaders) throws Exception {
        String status = code == 200 ? "OK" : code == 206 ? "Partial Content" : code == 204 ? "No Content" : code == 302 ? "Found" : code == 400 ? "Bad Request" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 413 ? "Payload Too Large" : code == 416 ? "Range Not Satisfiable" : code == 500 ? "Internal Server Error" : "OK";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n");
        if (ctype != null) sb.append("Content-Type: ").append(ctype).append("\r\n");
        if (contentLen >= 0) sb.append("Content-Length: ").append(contentLen).append("\r\n");
        if (extraHeaders == null || !extraHeaders.contains("Cache-Control:")) sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n");
        if (extraHeaders != null) sb.append(extraHeaders);
        sb.append("\r\n");
        os.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void send(OutputStream os, int code, String ctype, byte[] body, String extraHeaders) throws Exception {
        sendHeaders(os, code, ctype, body.length, extraHeaders);
        if (body.length > 0) os.write(body);
        os.flush();
    }

    private static void json(OutputStream os, int code, String s) throws Exception {
        send(os, code, "application/json; charset=utf-8", s.getBytes(StandardCharsets.UTF_8), null);
    }

    private static String param(String query, String key) {
        if (query == null) return "";
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            String k = i >= 0 ? kv.substring(0, i) : kv;
            if (!k.equals(key)) continue;
            try { return URLDecoder.decode(i >= 0 ? kv.substring(i + 1) : "", "UTF-8"); } catch (Exception e) { return i >= 0 ? kv.substring(i + 1) : ""; }
        }
        return "";
    }

    private static int intParam(String query, String key, int def) {
        try { String v = param(query, key); return v.isEmpty() ? def : Integer.parseInt(v); } catch (Exception e) { return def; }
    }

    private void handle(Socket sock) {
        try (Socket s = sock; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int c; byte[] tail = new byte[4]; int tn = 0; boolean done = false;
            while ((c = in.read()) >= 0) {
                head.write(c);
                tail[tn % 4] = (byte) c; tn++;
                if (tn >= 4) {
                    int i = (tn - 4) % 4;
                    if (tail[i] == '\r' && tail[(i + 1) % 4] == '\n' && tail[(i + 2) % 4] == '\r' && tail[(i + 3) % 4] == '\n') { done = true; break; }
                }
                if (head.size() > 65536) return;
            }
            if (!done) return;
            String hs = head.toString("ISO-8859-1");
            String[] lines = hs.split("\r\n");
            if (lines.length == 0) return;
            String[] rl = lines[0].split(" ");
            if (rl.length < 3) return;
            String method = rl[0], target = rl[1];
            Map<String, String> headers = new HashMap<String, String>();
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':'); if (k > 0) headers.put(lines[i].substring(0, k).trim().toLowerCase(Locale.US), lines[i].substring(k + 1).trim());
            }
            int clen = 0; try { clen = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Exception e) {}
            if (clen > 16 * 1024 * 1024) { send(out, 413, "text/plain", "too large".getBytes(StandardCharsets.UTF_8), null); return; }
            byte[] body = new byte[clen];
            int rd = 0; while (rd < clen) { int n = in.read(body, rd, clen - rd); if (n <= 0) break; rd += n; }

            String path = target, query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            try { path = URLDecoder.decode(path, "UTF-8"); } catch (Exception ignored) {}

            if ("/".equals(path) && query.contains("t=" + token)) {
                send(out, 302, "text/plain", new byte[0], "Set-Cookie: vt=" + token + "; HttpOnly; Path=/; SameSite=Strict\r\nLocation: /\r\n");
                return;
            }
            String cookie = headers.getOrDefault("cookie", "");
            if (!cookie.contains("vt=" + token)) { send(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8), null); return; }

            if ("/api/status".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("running", CacheScanner.RUNNING.get());
                o.put("phase", CacheScanner.phase == null ? "" : CacheScanner.phase);
                o.put("error", CacheScanner.lastError == null ? JSONObject.NULL : CacheScanner.lastError);
                o.put("log", new JSONArray(CacheScanner.LOG));
                o.put("debugLog", CacheScanner.debugEnabled(ctx));
                o.put("hasIndex", CacheStore.hasValidIndex(ctx));
                json(out, 200, o.toString()); return;
            }
            if ("/api/index".equals(path)) {
                try {
                    JSONObject sum = CacheStore.getSummary(ctx);
                    if (sum == null) json(out, 200, "{\"empty\":true}"); else json(out, 200, sum.toString());
                } catch (Exception e) {
                    json(out, 200, "{\"empty\":true}");
                }
                return;
            }
            if ("/api/detail".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    o = CacheStore.getDetail(ctx, param(query, "scope"), param(query, "id"),
                            param(query, "mode"), param(query, "q"), intParam(query, "limit", 24));
                    o.put("ok", true);
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/group-items".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    o = CacheStore.getGroupItems(ctx, param(query, "scope"), param(query, "id"),
                            param(query, "mode"), param(query, "q"), param(query, "group"),
                            intParam(query, "offset", 0), intParam(query, "limit", 36));
                    o.put("ok", true);
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/select-ids".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    o = CacheStore.getSelectableIds(ctx, param(query, "scope"), param(query, "id"),
                            param(query, "mode"), param(query, "q"), param(query, "group"));
                    o.put("ok", true);
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/file".equals(path)) {
                try {
                    JSONObject info = CacheStore.getFileInfo(ctx, param(query, "id"));
                    if (info == null) json(out, 404, "{\"ok\":false}");
                    else { info.put("ok", true); json(out, 200, info.toString()); }
                } catch (Exception e) {
                    json(out, 500, "{\"ok\":false}");
                }
                return;
            }
            if ("/api/lock".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    o = CacheStore.setLocked(ctx, req.optString("id", ""), req.optBoolean("locked", true));
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/lock-scope".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    o = CacheStore.setLockedScope(ctx, req.optString("scope", ""), req.optString("id", ""),
                            req.optString("q", "all"), req.optBoolean("locked", true));
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/summarize-delete".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    o = CacheStore.summarizeSelection(ctx, req.optJSONArray("ids"), req.optString("scope", ""), req.optString("scopeId", ""));
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/scan".equals(path)) {
                JSONObject o = new JSONObject();
                if (CacheScanner.RUNNING.get()) { o.put("started", false); o.put("error", "正在扫描中"); }
                else if (CacheScanner.DEL_RUNNING.get()) { o.put("started", false); o.put("error", "正在清理缓存，请等待清理完成"); }
                else {
                    String uin = "";
                    boolean fast = false;
                    try {
                        if (body.length > 0) {
                            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                            uin = req.optString("uin", "");
                            fast = req.optBoolean("fast", false);
                        }
                    } catch (Exception ignored) {}
                    o.put("started", CacheScanner.start(ctx, uin, fast));
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/delete".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (CacheScanner.DEL_RUNNING.get()) {
                        o.put("ok", true); o.put("started", false); o.put("running", true);
                    } else if (CacheScanner.RUNNING.get()) {
                        o.put("ok", false); o.put("error", "正在扫描中，请稍后再清理");
                    } else {
                        JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                        boolean started = CacheScanner.startDelete(ctx, req.optJSONArray("ids"),
                                req.optBoolean("skipShared", false), req.optString("scope", ""), req.optString("scopeId", ""));
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "无法启动清理任务");
                    }
                    json(out, 200, o.toString());
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                    json(out, 200, o.toString());
                }
                return;
            }
            if ("/api/delete-status".equals(path)) {
                try { json(out, 200, CacheScanner.getDeleteStatus().toString()); }
                catch (Exception e) { json(out, 200, "{\"running\":false,\"error\":\"status error\"}"); }
                return;
            }
            if ("/api/app-info".equals(path)) {
                try { json(out, 200, AppUpdater.appInfo(ctx).toString()); }
                catch (Exception e) { json(out, 200, "{\"ok\":false}"); }
                return;
            }
            if ("/api/check-update".equals(path)) {
                JSONObject o = new JSONObject();
                try { o = AppUpdater.checkLatest(ctx); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/download-update".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (AppUpdater.DL_RUNNING.get()) {
                        o.put("ok", true); o.put("started", false); o.put("running", true);
                    } else {
                        JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                        boolean started = AppUpdater.startDownload(ctx, req.optString("url", ""));
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "下载地址不受支持或正在下载中");
                    }
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/update-status".equals(path)) {
                try { json(out, 200, AppUpdater.getDownloadStatus().toString()); }
                catch (Exception e) { json(out, 200, "{\"running\":false,\"error\":\"status error\"}"); }
                return;
            }
            if ("/api/debug".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if ("POST".equalsIgnoreCase(method)) {
                        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
                        if (req.has("enabled")) CacheScanner.setDebugEnabled(ctx, req.optBoolean("enabled", false));
                        String act = req.optString("action", "");
                        if ("probe".equals(act)) o.put("summary", DebugReport.buildSummary(ctx, true));
                        else if ("clear".equals(act)) { CacheScanner.deleteTree(CacheScanner.debugDir(ctx)); o.put("summary", DebugReport.buildSummary(ctx, false)); }
                        else o.put("summary", DebugReport.buildSummary(ctx, false));
                        o.put("ok", true); o.put("enabled", CacheScanner.debugEnabled(ctx));
                    } else {
                        o.put("ok", true); o.put("enabled", CacheScanner.debugEnabled(ctx)); o.put("summary", DebugReport.buildSummary(ctx, false));
                    }
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/client-log".equals(path)) {
                try {
                    if (CacheScanner.debugEnabled(ctx)) {
                        String msg = new String(body, StandardCharsets.UTF_8);
                        if (msg.length() > 4000) msg = msg.substring(0, 4000);
                        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                        CacheScanner.appendDebugLog(ctx, "client-errors.log", ts + " " + msg + "\n");
                    }
                } catch (Exception ignored) {}
                json(out, 200, "{\"ok\":true}"); return;
            }
            if ("/api/preview".equals(path)) {
                try {
                    String id = param(query, "id");
                    boolean full = "1".equals(param(query, "full"));
                    String[] mp = CacheStore.resolveMediaPath(ctx, id, full, false);
                    if (mp == null) { send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null); return; }
                    String root = mp[0], p = mp[1];
                    if (p.isEmpty() || !p.startsWith(root + "/") || p.contains("/../")) { send(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8), null); return; }
                    byte[] bytes = CacheScanner.rootReadFile(p);
                    send(out, 200, sniffMime(bytes), bytes, "Cache-Control: private, max-age=300\r\n");
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    send(out, 500, "text/plain", msg.getBytes(StandardCharsets.UTF_8), null);
                }
                return;
            }
            if ("/api/preview-cleanup".equals(path)) {
                CacheScanner.clearPreviewVideo(ctx);
                json(out, 200, "{\"ok\":true}"); return;
            }
            if ("/api/video".equals(path)) {
                try {
                    String id = param(query, "id");
                    String[] mp = CacheStore.resolveMediaPath(ctx, id, true, true);
                    if (mp == null) { send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null); return; }
                    String root = mp[0], p = mp[1];
                    long sz = 0; try { sz = Long.parseLong(mp[2]); } catch (Exception ignored) {}
                    if (p.isEmpty() || !p.startsWith(root + "/") || p.contains("/../")) { send(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8), null); return; }
                    File vf = CacheScanner.preparePreviewVideo(ctx, p, sz);
                    sendFileWithRange(out, vf, "video/mp4", headers, method);
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    try { send(out, 500, "text/plain; charset=utf-8", msg.getBytes(StandardCharsets.UTF_8), null); } catch (Exception ignored) {}
                }
                return;
            }

            if ("/".equals(path)) path = "/index.html";
            if (path.startsWith("/")) path = path.substring(1);
            if (path.contains("..") || path.isEmpty()) { send(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8), null); return; }
            try {
                AssetManager am = ctx.getAssets();
                InputStream as = am.open("web/" + path);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int n;
                while ((n = as.read(buf)) > 0) bo.write(buf, 0, n);
                as.close();
                send(out, 200, mime(path), bo.toByteArray(), null);
            } catch (Exception e) {
                send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null);
            }
        } catch (Exception ignored) {}
    }

    private static void sendFileWithRange(OutputStream out, File f, String ctype, Map<String, String> headers, String method) throws Exception {
        long len = f.length();
        String range = headers.get("range");
        long start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && len > 0) {
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (s1.isEmpty() && !s2.isEmpty()) {
                        long suf = Long.parseLong(s2);
                        start = Math.max(0, len - suf);
                        end = len - 1;
                    } else {
                        start = Long.parseLong(s1);
                        end = s2.isEmpty() ? len - 1 : Math.min(len - 1, Long.parseLong(s2));
                    }
                    if (start < 0 || start >= len || end < start) {
                        sendHeaders(out, 416, "text/plain", 0, "Content-Range: bytes */" + len + "\r\n");
                        out.flush();
                        return;
                    }
                    partial = true;
                } catch (Exception ignored) { start = 0; end = len - 1; partial = false; }
            }
        }
        long sendLen = len == 0 ? 0 : (end - start + 1);
        StringBuilder extra = new StringBuilder("Cache-Control: no-store\r\nAccept-Ranges: bytes\r\n");
        if (partial) extra.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n");
        sendHeaders(out, partial ? 206 : 200, ctype, sendLen, extra.toString());
        if ("HEAD".equalsIgnoreCase(method) || sendLen == 0) { out.flush(); return; }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            if (start > 0) raf.seek(start);
            byte[] buf = new byte[65536];
            long rem = sendLen;
            while (rem > 0) {
                int toRead = (int) Math.min(buf.length, rem);
                int n = raf.read(buf, 0, toRead);
                if (n <= 0) break;
                out.write(buf, 0, n);
                rem -= n;
            }
        }
        out.flush();
    }
}
