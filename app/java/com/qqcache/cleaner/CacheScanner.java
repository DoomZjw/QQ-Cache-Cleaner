package com.qqcache.cleaner;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only QQ cache inventory + per-chat reference mapping + safe targeted delete + low-space fallback. */
final class CacheScanner {
    static final String PREFS = "qqcache_prefs";
    static final String QQ_DATA = "/data/user/0/com.tencent.mobileqq";
    static final String QQ_DB = QQ_DATA + "/databases/nt_db";
    static final String QQ_UID = QQ_DATA + "/files/uid";
    static final String QQ_MEDIA = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ";
    static final String QQ_MEDIA_ALT = "/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ";
    /** Test-only root, only settable to /data/local/tmp/qqcache-test... by MainActivity. */
    static volatile String CUSTOM_ROOT = "";

    static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    static volatile String phase = "";
    static volatile String lastError = null;
    static final List<String> LOG = Collections.synchronizedList(new ArrayList<String>());
    static volatile long T0 = 0;
    static volatile JSONObject INDEX = null;
    static volatile boolean DEBUG_LOG = false;

    private static final Pattern UID_TOKEN_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");
    private static final Pattern BEACON_PAIR_RE = Pattern.compile("\"home_uin\"\\s*:\\s*\"([0-9]{5,12})\"[^\\}]{0,120}\"uid\"\\s*:\\s*\"(u_[A-Za-z0-9_-]{18,32})\"");
    private static final Pattern UIN_UID_HASH_RE = Pattern.compile("([0-9]{5,12})###(u_[A-Za-z0-9_-]{18,32})");

    private static final Semaphore PREVIEW_SEM = new Semaphore(4);
    private static final long PREVIEW_CACHE_MAX_BYTES = 18L * 1024 * 1024;
    private static final int PREVIEW_CACHE_MAX_ITEM = 4 * 1024 * 1024;
    private static final LinkedHashMap<String, byte[]> PREVIEW_CACHE = new LinkedHashMap<String, byte[]>(64, 0.75f, true);
    private static long previewCacheBytes = 0;

    static void clearPreviewCache() {
        synchronized (PREVIEW_CACHE) {
            PREVIEW_CACHE.clear();
            previewCacheBytes = 0;
        }
    }

    static boolean debugEnabled(Context ctx) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean on = sp.getBoolean("debug_log", false);
            DEBUG_LOG = on;
            return on;
        } catch (Exception e) { return DEBUG_LOG; }
    }

    static void setDebugEnabled(Context ctx, boolean on) {
        DEBUG_LOG = on;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
               .edit().putBoolean("debug_log", on).apply();
        } catch (Exception ignored) {}
    }

    static String activeRoot() {
        String c = CUSTOM_ROOT == null ? "" : CUSTOM_ROOT.trim();
        if (c.startsWith("/data/local/tmp/qqcache-test")) return c;
        return QQ_MEDIA;
    }

    static boolean isAllowedRoot(String root) {
        if (root == null || root.isEmpty()) return false;
        return QQ_MEDIA.equals(root) || QQ_MEDIA_ALT.equals(root) || root.startsWith("/data/local/tmp/qqcache-test");
    }

    static File workDir(Context ctx) { return new File(ctx.getFilesDir(), "cache-scan"); }
    static File debugDir(Context ctx) { return new File(workDir(ctx), "debug"); }
    static File indexFile(Context ctx) { return new File(workDir(ctx), "index.json"); }
    static File logFile(Context ctx) { return new File(workDir(ctx), "last-scan.log"); }
    static File previewVideoFile(Context ctx) { return new File(workDir(ctx), "preview-video.mp4"); }
    private static volatile String previewVideoSrc = "";

    static synchronized void clearPreviewVideo(Context ctx) {
        previewVideoSrc = "";
        try { previewVideoFile(ctx).delete(); } catch (Exception ignored) {}
    }

    /** Stage a single clicked MP4 into a reusable temp file so LocalServer can serve true HTTP 206 Range requests. */
    static synchronized File preparePreviewVideo(Context ctx, String path, long expectedSize) throws Exception {
        File out = previewVideoFile(ctx);
        if (path.equals(previewVideoSrc) && out.isFile() && out.length() > 0) return out;
        out.delete();
        previewVideoSrc = "";
        File work = workDir(ctx); work.mkdirs();
        long usable = work.getUsableSpace();
        if (expectedSize > 200L * 1024 * 1024) throw new RuntimeException("视频超过 200 MB，暂不支持内置播放");
        if (expectedSize > 0 && usable < expectedSize + 32L * 1024 * 1024) throw new RuntimeException("剩余空间不足，无法缓冲该视频");
        java.lang.Process p = startRootCmd("cat -- " + shEscape(path));
        try (InputStream in = p.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
            byte[] b = new byte[65536]; int n;
            while ((n = in.read(b)) > 0) fo.write(b, 0, n);
        } catch (Exception e) {
            out.delete();
            throw e;
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
        int code = p.waitFor();
        if (code != 0 || !out.isFile() || out.length() == 0) {
            out.delete();
            throw new RuntimeException("读取视频失败(" + code + ")");
        }
        previewVideoSrc = path;
        return out;
    }

    static void log(String s) {
        long el = T0 > 0 ? System.currentTimeMillis() - T0 : 0;
        LOG.add("[" + el + "ms] " + s);
        if (LOG.size() > 400) LOG.remove(0);
    }
    static void dlog(String s) { if (DEBUG_LOG) log("[DEBUG] " + s); }

    static void appendDebugLog(Context ctx, String relName, String text) {
        try {
            File f = new File(debugDir(ctx), relName);
            File p = f.getParentFile(); if (p != null) p.mkdirs();
            if (f.exists() && f.length() > 512 * 1024) {
                byte[] old = readAll(f);
                int keep = Math.min(old.length, 256 * 1024);
                try (FileOutputStream fo = new FileOutputStream(f, false)) { fo.write(old, old.length - keep, keep); }
            }
            try (FileOutputStream fo = new FileOutputStream(f, true)) { fo.write(text.getBytes(StandardCharsets.UTF_8)); }
        } catch (Exception ignored) {}
    }

    static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    static String readText(File f) { try { return new String(readAll(f), StandardCharsets.UTF_8); } catch (Exception e) { return null; } }
    static void writeText(File f, String s) throws Exception {
        File p = f.getParentFile(); if (p != null) p.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) { fo.write(s.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(f)) { try (FileOutputStream fo2 = new FileOutputStream(f)) { fo2.write(s.getBytes(StandardCharsets.UTF_8)); } tmp.delete(); }
    }
    static JSONObject readJson(File f) { String s = readText(f); if (s == null) return null; try { return new JSONObject(s); } catch (Exception e) { return null; } }
    static byte[] readAll(File f) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(f)) { byte[] b = new byte[32768]; int n; while ((n = in.read(b)) > 0) bo.write(b, 0, n); }
        return bo.toByteArray();
    }
    static String shEscape(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
    static String md5hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    static String ntDirForUid(String uid) {
        return "nt_qq_" + md5hex(md5hex(uid) + "nt_kernel");
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) { File[] cs = f.listFiles(); if (cs != null) for (File c : cs) deleteTree(c); }
        f.delete();
    }

    static String exec(String[] cmd, File workDir) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workDir != null) pb.directory(workDir);
        pb.redirectErrorStream(true);
        java.lang.Process p = pb.start();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        }
        int code = p.waitFor();
        String out = new String(bo.toByteArray(), StandardCharsets.UTF_8);
        if (code != 0) throw new RuntimeException("命令失败(" + code + "): " + (out.length() > 500 ? out.substring(0, 500) : out));
        return out;
    }

    static java.lang.Process startRootCmd(String cmd) throws Exception {
        String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
        Exception last = null;
        for (String c : cands) {
            try { return new ProcessBuilder(c, "-c", cmd).redirectErrorStream(false).start(); }
            catch (java.io.IOException e) { last = e; }
        }
        throw new RuntimeException("找不到 su（请在 root 管理器里授权）: " + last);
    }

    static String runRoot(String scriptPath, File workDir) {
        String cmd = "sh " + shEscape(scriptPath);
        String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
        Exception last = null;
        for (String c : cands) {
            try { return exec(new String[]{c, "-c", cmd}, workDir); }
            catch (java.io.IOException e) { last = e; }
            catch (Exception e) { throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage()); }
        }
        throw new RuntimeException("找不到 su（请在 root 管理器里授权）: " + last);
    }

    static String filePath(String root, JSONObject fo) {
        if (fo == null) return "";
        String p = fo.optString("path", "");
        if (!p.isEmpty()) return p;
        String rel = fo.optString("rel", "");
        if (rel.isEmpty() || root == null || root.isEmpty()) return "";
        return root + "/" + rel;
    }

    static String fileKind(JSONObject fo) {
        if (fo == null) return "";
        String k = fo.optString("kind", "");
        if (!k.isEmpty()) return k;
        String q = fo.optString("quality", "");
        if ("video".equals(q)) return "video";
        if ("video_thumb".equals(q)) return "video_thumb";
        return "image";
    }

    /** Zero-copy streaming decrypt from a root-owned QQ database straight into plainOut (no encrypted DB copy on disk). */
    static void rootDecryptDb(final String label, String remoteDb, String remoteWal, long dbSize, long walSize, File plainOut, File tmpWal, final String uidHash) throws Exception {
        java.lang.Process p = startRootCmd("cat -- " + shEscape(remoteDb));
        SqlCipherDecrypt.Keys keys;
        ByteArrayOutputStream eb = new ByteArrayOutputStream();
        Thread errDrainer = new Thread(() -> {
            try (InputStream ein = p.getErrorStream()) {
                byte[] b = new byte[1024]; int n;
                while ((n = ein.read(b)) > 0 && eb.size() < 4096) eb.write(b, 0, n);
            } catch (Exception ignored) {}
        }, "qqcache-err");
        errDrainer.setDaemon(true);
        errDrainer.start();
        try (InputStream in = p.getInputStream()) {
            SqlCipherDecrypt.ProgressListener pl = dbSize > 32L * 1024 * 1024 ? done -> {
                int pct = (int) Math.min(99, (done * 100L) / Math.max(1L, dbSize));
                phase = "流式解密 " + label + " (" + fmtSize(done) + " / " + fmtSize(dbSize) + " · " + pct + "%)";
            } : null;
            keys = SqlCipherDecrypt.decryptStream(in, plainOut, rand -> md5hex(uidHash + rand).getBytes(StandardCharsets.US_ASCII), pl);
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
        int code = p.waitFor();
        try { errDrainer.join(500); } catch (Exception ignored) {}
        if (code != 0) {
            String err = new String(eb.toByteArray(), StandardCharsets.UTF_8).trim();
            if (!err.isEmpty()) throw new RuntimeException("读取库失败(" + code + "): " + err);
        }

        // Optional WAL apply (only copy small WAL if enough free space; delete immediately after applying)
        if (walSize > 32 && remoteWal != null && !remoteWal.isEmpty()) {
            long usable = plainOut.getParentFile() != null ? plainOut.getParentFile().getUsableSpace() : 0;
            if (walSize <= 128L * 1024 * 1024 && usable > walSize + 32L * 1024 * 1024) {
                java.lang.Process wp = startRootCmd("cat -- " + shEscape(remoteWal));
                try (InputStream win = wp.getInputStream(); FileOutputStream wout = new FileOutputStream(tmpWal)) {
                    byte[] b = new byte[32768]; int n;
                    while ((n = win.read(b)) > 0) wout.write(b, 0, n);
                } finally {
                    try { wp.destroy(); } catch (Exception ignored) {}
                }
                wp.waitFor();
                try { SqlCipherDecrypt.applyWal(tmpWal, plainOut, keys); }
                finally { tmpWal.delete(); }
            } else {
                dlog("跳过过大或空间不足的 WAL: " + fmtSize(walSize) + " (可用 " + fmtSize(usable) + ")");
            }
        }
    }

    /** Read a cache file as root for preview (bounded concurrency + in-memory LRU); never writes to app storage. */
    static byte[] rootReadFile(String path) throws Exception {
        synchronized (PREVIEW_CACHE) {
            byte[] hit = PREVIEW_CACHE.get(path);
            if (hit != null) return hit;
        }
        PREVIEW_SEM.acquire();
        try {
            synchronized (PREVIEW_CACHE) {
                byte[] hit = PREVIEW_CACHE.get(path);
                if (hit != null) return hit;
            }
            java.lang.Process p = startRootCmd("cat -- " + shEscape(path));
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[32768]; int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                    if (bo.size() > 64 * 1024 * 1024) { p.destroy(); throw new RuntimeException("预览文件过大"); }
                }
            }
            ByteArrayOutputStream eb = new ByteArrayOutputStream();
            try (InputStream in = p.getErrorStream()) { byte[] b = new byte[1024]; int n; while ((n = in.read(b)) > 0) eb.write(b, 0, n); }
            int code = p.waitFor();
            if (code == 0) {
                byte[] data = bo.toByteArray();
                if (data.length > 0 && data.length <= PREVIEW_CACHE_MAX_ITEM) {
                    synchronized (PREVIEW_CACHE) {
                        byte[] prev = PREVIEW_CACHE.put(path, data);
                        if (prev != null) previewCacheBytes -= prev.length;
                        previewCacheBytes += data.length;
                        Iterator<Map.Entry<String, byte[]>> it = PREVIEW_CACHE.entrySet().iterator();
                        while (previewCacheBytes > PREVIEW_CACHE_MAX_BYTES && it.hasNext()) {
                            Map.Entry<String, byte[]> old = it.next();
                            previewCacheBytes -= old.getValue().length;
                            it.remove();
                        }
                    }
                }
                return data;
            }
            String err = new String(eb.toByteArray(), StandardCharsets.UTF_8);
            throw new RuntimeException("读取失败(" + code + "): " + (err.length() > 240 ? err.substring(0, 240) : err));
        } finally {
            PREVIEW_SEM.release();
        }
    }

    /** Stream a cache file (e.g. MP4 video) directly from root cat to HTTP OutputStream without buffering in RAM. */
    static void rootStreamFile(String path, OutputStream out) throws Exception {
        java.lang.Process p = startRootCmd("cat -- " + shEscape(path));
        try (InputStream in = p.getInputStream()) {
            byte[] b = new byte[32768]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            out.flush();
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
    }

    /** Collect privacy-safe storage & directory breakdown (no chat contents, no keys) to diagnose blind spots. */
    static String collectDiagnostics(Context ctx) {
        StringBuilder sb = new StringBuilder();
        File work = workDir(ctx);
        work.mkdirs();
        sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        sb.append("appFiles.usable=").append(fmtSize(work.getUsableSpace()))
          .append(" total=").append(fmtSize(work.getTotalSpace())).append("\n");
        File scripts = new File(work, "diag_scripts");
        scripts.mkdirs();
        File sh = new File(scripts, "diag.sh");
        String root = activeRoot();
        String s = "#!/system/bin/sh\n"
                + "echo '=== df ==='\n"
                + "df -h /data /sdcard 2>/dev/null || df /data 2>/dev/null || true\n"
                + "echo '=== nt_db sizes ==='\n"
                + "for d in " + shEscape(QQ_DB) + "/nt_qq_*; do\n"
                + "  [ -d \"$d\" ] || continue\n"
                + "  echo \"dir=$(basename \"$d\")\"\n"
                + "  ls -la \"$d\" 2>/dev/null | head -40\n"
                + "done\n"
                + "echo '=== files/uid count ==='\n"
                + "if [ -d " + shEscape(QQ_UID) + " ]; then ls -1A " + shEscape(QQ_UID) + " 2>/dev/null | wc -l; else echo MISSING; fi\n"
                + "echo '=== QQ_DATA top dirs (KB) ==='\n"
                + "du -sk " + shEscape(QQ_DATA) + "/* 2>/dev/null | sort -rn | head -15\n"
                + "echo '=== MEDIA top dirs (KB) ==='\n"
                + "M=" + shEscape(root) + "\n"
                + "[ -d \"$M\" ] || M=" + shEscape(QQ_MEDIA_ALT) + "\n"
                + "echo \"media_root=$M\"\n"
                + "if [ -d \"$M\" ]; then du -sk \"$M\"/* 2>/dev/null | sort -rn | head -20; else echo MEDIA_MISSING; fi\n"
                + "echo '=== chatpic subdirs (KB) ==='\n"
                + "if [ -d \"$M/chatpic\" ]; then du -sk \"$M/chatpic\"/* 2>/dev/null | sort -rn; fi\n";
        try {
            writeText(sh, s);
            String out = runRoot(sh.getAbsolutePath(), work);
            // Redact any full u_... UIDs or long QQ numbers inside directory names if present
            out = UID_TOKEN_RE.matcher(out).replaceAll("u_***");
            sb.append(out);
        } catch (Exception e) {
            sb.append("diag_error=").append(e.getMessage()).append("\n");
        } finally {
            deleteTree(scripts);
        }
        String text = sb.toString();
        try { writeText(new File(debugDir(ctx), "last-diag.txt"), text); } catch (Exception ignored) {}
        return text;
    }

    static JSONObject loadIndex(Context ctx) {
        if (INDEX != null) return INDEX;
        JSONObject idx = readJson(indexFile(ctx));
        if (idx == null) return null;
        String r = idx.optString("root", "");
        String cur = activeRoot();
        boolean matches = cur.equals(r) || (QQ_MEDIA.equals(cur) && QQ_MEDIA_ALT.equals(r));
        if (!matches) return null;
        INDEX = idx;
        return idx;
    }

    static boolean start(Context ctx) { return start(ctx, "", false); }
    static boolean start(Context ctx, final String targetUin) { return start(ctx, targetUin, false); }

    static boolean start(Context ctx, final String targetUin, final boolean fastCacheOnly) {
        final Context app = ctx.getApplicationContext();
        if (!RUNNING.compareAndSet(false, true)) return false;
        Thread t = new Thread(() -> runScan(app, targetUin == null ? "" : targetUin.trim(), fastCacheOnly), "qqcache-scan");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static final class Identity {
        String uin = "", uid = "", ntDirName = "", ntDirPath = "", source = "";
        long lastMod = 0;
        final Map<String, Long> dbSizes = new HashMap<String, Long>();
    }

    static void scanFileForUids(File f, Set<String> targetDirs, Map<String, Identity> matchedByDir, String sourceTag) {
        if (f == null || !f.isFile() || f.length() == 0 || f.length() > 32L * 1024 * 1024) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[256 * 1024];
            String tail = "";
            int n;
            Map<String, String> uinByUid = new HashMap<String, String>();
            while ((n = in.read(buf)) > 0) {
                String chunk = tail + new String(buf, 0, n, StandardCharsets.ISO_8859_1);
                Matcher pm = BEACON_PAIR_RE.matcher(chunk);
                while (pm.find()) uinByUid.put(pm.group(2), pm.group(1));
                Matcher hm = UIN_UID_HASH_RE.matcher(chunk);
                while (hm.find()) uinByUid.put(hm.group(2), hm.group(1));
                Matcher um = UID_TOKEN_RE.matcher(chunk);
                while (um.find()) {
                    String uid = um.group();
                    String dn = ntDirForUid(uid);
                    if (targetDirs.contains(dn)) {
                        Identity cur = matchedByDir.get(dn);
                        if (cur == null) {
                            cur = new Identity();
                            cur.uid = uid; cur.ntDirName = dn; cur.source = sourceTag;
                            matchedByDir.put(dn, cur);
                        }
                        if (cur.uin.isEmpty() && uinByUid.containsKey(uid)) cur.uin = uinByUid.get(uid);
                    }
                }
                for (Identity cur : matchedByDir.values()) {
                    if (cur.uin.isEmpty() && uinByUid.containsKey(cur.uid)) cur.uin = uinByUid.get(cur.uid);
                }
                tail = chunk.length() > 256 ? chunk.substring(chunk.length() - 256) : chunk;
            }
        } catch (Exception ignored) {}
    }

    static List<Identity> resolveIdentities(Map<String, Long> ntDirs, List<String> uidNames, List<String> gproNames, File fallbackDir) throws Exception {
        Set<String> targetDirs = ntDirs.keySet();
        Map<String, Identity> matched = new LinkedHashMap<String, Identity>();

        if (uidNames != null) {
            for (String n : uidNames) {
                int i = n.indexOf("###");
                if (i > 0) {
                    String uin = n.substring(0, i).trim();
                    String uid = n.substring(i + 3).trim();
                    String dn = ntDirForUid(uid);
                    if (targetDirs.contains(dn)) {
                        Identity id = new Identity();
                        id.uin = uin; id.uid = uid; id.ntDirName = dn; id.source = "files/uid";
                        matched.put(dn, id);
                    }
                } else {
                    Matcher m = UID_TOKEN_RE.matcher(n);
                    while (m.find()) {
                        String uid = m.group(), dn = ntDirForUid(uid);
                        if (targetDirs.contains(dn) && !matched.containsKey(dn)) {
                            Identity id = new Identity();
                            id.uid = uid; id.ntDirName = dn; id.source = "files/uid";
                            matched.put(dn, id);
                        }
                    }
                }
            }
        }
        if (gproNames != null && matched.size() < targetDirs.size()) {
            for (String fn : gproNames) {
                Matcher m = UID_TOKEN_RE.matcher(fn);
                while (m.find()) {
                    String uid = m.group(), dn = ntDirForUid(uid);
                    if (targetDirs.contains(dn) && !matched.containsKey(dn)) {
                        Identity id = new Identity();
                        id.uid = uid; id.ntDirName = dn; id.source = "gpro_db";
                        matched.put(dn, id);
                    }
                }
            }
        }
        if (fallbackDir != null && fallbackDir.isDirectory() && matched.size() < targetDirs.size()) {
            scanFallbackTree(fallbackDir, targetDirs, matched);
        }

        List<Identity> found = new ArrayList<Identity>();
        for (Map.Entry<String, Identity> en : matched.entrySet()) {
            Identity id = en.getValue();
            Long lm = ntDirs.get(id.ntDirName);
            id.lastMod = lm == null ? 0L : lm.longValue();
            found.add(id);
        }
        Collections.sort(found, (a, b) -> Long.compare(b.lastMod, a.lastMod));
        return found;
    }

    private static void scanFallbackTree(File dir, Set<String> targetDirs, Map<String, Identity> matched) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) scanFallbackTree(f, targetDirs, matched);
            else scanFileForUids(f, targetDirs, matched, dir.getName());
        }
    }

    static Identity selectIdentity(List<Identity> all, String targetKey) {
        if (targetKey != null && !targetKey.isEmpty()) {
            for (Identity id : all) {
                if (targetKey.equals(id.uin) || targetKey.equals(id.ntDirName)) return id;
            }
        }
        return all.get(0);
    }

    static final class Inv {
        String id = "", rel = "", path = "", name = "", origName = "", area = "", kind = "", quality = "", md5 = "", preview = "", fullPreview = "";
        long size = 0, mtime = 0, duration = 0;
        int w = 0, h = 0;
        final Set<String> chats = new LinkedHashSet<String>();
    }

    private static boolean isNoSpaceError(Throwable t) {
        while (t != null) {
            String m = t.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) return true;
            t = t.getCause();
        }
        return false;
    }

    static void runScan(Context ctx, String targetUin, boolean fastCacheOnly) {
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis(); phase = fastCacheOnly ? "极速直扫 QQ 缓存" : "检测 QQ 账号与存储空间";
        DEBUG_LOG = debugEnabled(ctx);
        clearPreviewCache();
        clearPreviewVideo(ctx);
        File work = workDir(ctx);
        File dbDir = new File(work, "db"), uidMeta = new File(work, "uid_meta"), plain = new File(work, "plain"), scripts = new File(work, "scripts");
        try {
            work.mkdirs();
            deleteTree(dbDir); deleteTree(uidMeta); deleteTree(plain); deleteTree(scripts);
            dbDir.mkdirs(); plain.mkdirs(); scripts.mkdirs();
            long usable = work.getUsableSpace();
            log("开始扫描（可用空间 " + fmtSize(usable) + (fastCacheOnly ? "，极速免解密模式" : "") + "）");

            List<Identity> allIds = new ArrayList<Identity>();
            Identity id = null;
            boolean lowSpaceMode = fastCacheOnly;
            String lowSpaceReason = fastCacheOnly ? "已使用极速免解密模式直接扫描缓存（不解密聊天库，0 临时空间占用）；如需按具体群聊/私聊分类，点击顶部刷新即可全量扫描。" : "";
            QqParser.Result res = null;

            if (!fastCacheOnly) {
                File shProbe = new File(scripts, "probe.sh");
                String sProbe = "#!/system/bin/sh\n"
                        + "DB=" + shEscape(QQ_DB) + "\n"
                        + "UID=" + shEscape(QQ_UID) + "\n"
                        + "if [ ! -d \"$DB\" ]; then echo NO_QQ_DB; exit 0; fi\n"
                        + "for d in \"$DB\"/nt_qq_*; do\n"
                        + "  [ -d \"$d\" ] || continue\n"
                        + "  dn=$(basename \"$d\")\n"
                        + "  t1=0; t2=0\n"
                        + "  [ -f \"$d/nt_msg.db\" ] && t1=$(stat -c '%Y' \"$d/nt_msg.db\" 2>/dev/null || echo 0)\n"
                        + "  [ -f \"$d/nt_msg.db-wal\" ] && t2=$(stat -c '%Y' \"$d/nt_msg.db-wal\" 2>/dev/null || echo 0)\n"
                        + "  [ \"$t2\" -gt \"$t1\" ] 2>/dev/null && t1=\"$t2\"\n"
                        + "  printf 'DIR|%s|%s\\n' \"$dn\" \"$t1\"\n"
                        + "  for n in nt_msg.db nt_msg.db-wal group_info.db group_info.db-wal profile_info.db profile_info.db-wal; do\n"
                        + "    if [ -f \"$d/$n\" ]; then\n"
                        + "      sz=$(stat -c '%s' \"$d/$n\" 2>/dev/null || echo 0)\n"
                        + "      printf 'SZ|%s|%s|%s\\n' \"$dn\" \"$n\" \"$sz\"\n"
                        + "    fi\n"
                        + "  done\n"
                        + "  for f in \"$d\"/*u_*; do\n"
                        + "    [ -e \"$f\" ] && printf 'GPRO|%s\\n' \"$(basename \"$f\")\"\n"
                        + "  done\n"
                        + "done\n"
                        + "if [ -d \"$UID\" ]; then\n"
                        + "  echo UID_DIR_OK\n"
                        + "  for f in \"$UID\"/*; do\n"
                        + "    [ -e \"$f\" ] && printf 'UIDF|%s\\n' \"$(basename \"$f\")\"\n"
                        + "  done\n"
                        + "else\n"
                        + "  echo UID_DIR_MISSING\n"
                        + "fi\n"
                        + "echo PROBE_DONE\n";
                writeText(shProbe, sProbe);
                String probeOut = runRoot(shProbe.getAbsolutePath(), work);
                if (probeOut.contains("NO_QQ_DB")) throw new RuntimeException("找不到 QQ 数据库；请确认已安装并登录 QQ，并允许 root");
                if (!probeOut.contains("PROBE_DONE")) throw new RuntimeException("探测 QQ 目录失败: " + probeOut.trim());

                Map<String, Long> ntDirs = new LinkedHashMap<String, Long>();
                Map<String, Map<String, Long>> sizesByDir = new HashMap<String, Map<String, Long>>();
                List<String> uidNames = new ArrayList<String>();
                List<String> gproNames = new ArrayList<String>();
                boolean uidDirExists = probeOut.contains("UID_DIR_OK");
                for (String line : probeOut.split("\n")) {
                    if (line.startsWith("DIR|")) {
                        String[] parts = line.split("\\|");
                        if (parts.length >= 3) {
                            long lm = 0; try { lm = Long.parseLong(parts[2].trim()); } catch (Exception ignored) {}
                            ntDirs.put(parts[1].trim(), lm);
                        }
                    } else if (line.startsWith("SZ|")) {
                        String[] parts = line.split("\\|");
                        if (parts.length >= 4) {
                            String dn = parts[1].trim(), fn = parts[2].trim();
                            long sz = 0; try { sz = Long.parseLong(parts[3].trim()); } catch (Exception ignored) {}
                            Map<String, Long> dm = sizesByDir.get(dn);
                            if (dm == null) { dm = new HashMap<String, Long>(); sizesByDir.put(dn, dm); }
                            dm.put(fn, sz);
                        }
                    } else if (line.startsWith("UIDF|")) {
                        uidNames.add(line.substring(5).trim());
                    } else if (line.startsWith("GPRO|")) {
                        gproNames.add(line.substring(5).trim());
                    }
                }
                if (ntDirs.isEmpty()) throw new RuntimeException("QQ 的 nt_db 下没有找到任何账号数据库目录");
                log("探测到 " + ntDirs.size() + " 个账号目录，files/uid " + (uidDirExists ? (uidNames.size() + " 项") : "不存在"));

                allIds = resolveIdentities(ntDirs, uidNames, gproNames, null);
                if (allIds.size() < ntDirs.size() && usable > 48L * 1024 * 1024) {
                    phase = "从 QQ 配置中定位账号 UID";
                    log("启用 beacon/mmkv/shared_prefs 兜底查找 UID");
                    uidMeta.mkdirs();
                    File shMeta = new File(scripts, "probe_meta.sh");
                    String sMeta = "#!/system/bin/sh\n"
                            + "QQ=" + shEscape(QQ_DATA) + "\n"
                            + "OUT=" + shEscape(uidMeta.getAbsolutePath()) + "\n"
                            + "mkdir -p \"$OUT/beacon\" \"$OUT/sp\" \"$OUT/mmkv\" \"$OUT/uid\"\n"
                            + "i=0\n"
                            + "for b in \"$QQ\"/databases/beacon_db* \"$QQ\"/databases/nt_db/*.db; do\n"
                            + "  [ -f \"$b\" ] || continue\n"
                            + "  sz=$(stat -c '%s' \"$b\" 2>/dev/null || echo 99999999)\n"
                            + "  if [ \"$sz\" -le 33554432 ] 2>/dev/null; then cp -f \"$b\" \"$OUT/beacon/$i.dat\" 2>/dev/null || true; i=$((i+1)); fi\n"
                            + "done\n"
                            + "if [ -d \"$QQ/shared_prefs\" ]; then\n"
                            + "  for f in \"$QQ/shared_prefs\"/*.xml; do\n"
                            + "    [ -f \"$f\" ] || continue\n"
                            + "    sz=$(stat -c '%s' \"$f\" 2>/dev/null || echo 99999999)\n"
                            + "    if [ \"$sz\" -le 4194304 ] 2>/dev/null; then cp -f \"$f\" \"$OUT/sp/$i.xml\" 2>/dev/null || true; i=$((i+1)); fi\n"
                            + "  done\n"
                            + "fi\n"
                            + "if [ -d \"$QQ/files/mmkv\" ]; then\n"
                            + "  find \"$QQ/files/mmkv\" -maxdepth 2 -type f 2>/dev/null | while IFS= read -r f; do\n"
                            + "    case \"$f\" in *.crc) continue;; esac\n"
                            + "    sz=$(stat -c '%s' \"$f\" 2>/dev/null || echo 99999999)\n"
                            + "    if [ \"$sz\" -le 4194304 ] 2>/dev/null; then cp -f \"$f\" \"$OUT/mmkv/$i.dat\" 2>/dev/null || true; i=$((i+1)); fi\n"
                            + "  done\n"
                            + "fi\n"
                            + "if [ -d \"$QQ/files/uid\" ]; then\n"
                            + "  for f in \"$QQ/files/uid\"/*; do\n"
                            + "    [ -f \"$f\" ] || continue\n"
                            + "    sz=$(stat -c '%s' \"$f\" 2>/dev/null || echo 99999999)\n"
                            + "    if [ \"$sz\" -le 4194304 ] 2>/dev/null; then cp -f \"$f\" \"$OUT/uid/$i.dat\" 2>/dev/null || true; i=$((i+1)); fi\n"
                            + "  done\n"
                            + "fi\n"
                            + "chown -R " + Process.myUid() + ":" + Process.myUid() + " \"$OUT\" 2>/dev/null || true\n"
                            + "chmod -R u+rwX \"$OUT\" 2>/dev/null || true\n"
                            + "restorecon -R \"$OUT\" 2>/dev/null || true\n"
                            + "echo META_OK\n";
                    writeText(shMeta, sMeta);
                    runRoot(shMeta.getAbsolutePath(), work);
                    allIds = resolveIdentities(ntDirs, uidNames, gproNames, uidMeta);
                    deleteTree(uidMeta);
                }

                id = allIds.isEmpty() ? null : selectIdentity(allIds, targetUin);
                if (id != null && sizesByDir.containsKey(id.ntDirName)) id.dbSizes.putAll(sizesByDir.get(id.ntDirName));

                long ntMsgSize = (id != null && id.dbSizes.containsKey("nt_msg.db")) ? id.dbSizes.get("nt_msg.db") : 0L;
                long giSize = (id != null && id.dbSizes.containsKey("group_info.db")) ? id.dbSizes.get("group_info.db") : 0L;
                long piSize = (id != null && id.dbSizes.containsKey("profile_info.db")) ? id.dbSizes.get("profile_info.db") : 0L;
                long needDbBytes = ntMsgSize + giSize + piSize;
                log("核心库总大小 " + fmtSize(needDbBytes) + " (nt_msg=" + fmtSize(ntMsgSize) + ", group=" + fmtSize(giSize) + ", profile=" + fmtSize(piSize) + ")");

                if (id == null) {
                    lowSpaceMode = true;
                    lowSpaceReason = "未能匹配到账号 UID，已自动切换为免解密直扫模式，仍可直接清理大文件、视频与原图缓存。";
                    log(lowSpaceReason);
                } else if (usable < needDbBytes + 160L * 1024 * 1024) {
                    lowSpaceMode = true;
                    lowSpaceReason = "手机可用空间仅 " + fmtSize(usable) + "，暂不足以安全解密 " + fmtSize(needDbBytes) + " 的 QQ 聊天库；已自动切换为低空间直扫模式，请先清理大文件/视频/原图腾出空间后再点刷新获取完整按聊天归类。";
                    log("空间不足(" + fmtSize(usable) + " < " + fmtSize(needDbBytes + 160L * 1024 * 1024) + ")，启用低空间直扫模式");
                } else {
                    try {
                        String srcDir = QQ_DB + "/" + id.ntDirName;
                        String uidHash = md5hex(id.uid);
                        for (String name : new String[]{"nt_msg", "group_info", "profile_info"}) {
                            long dsz = id.dbSizes.containsKey(name + ".db") ? id.dbSizes.get(name + ".db") : 0L;
                            if (dsz <= 0) { log("缺失 " + name + ".db，跳过"); continue; }
                            long wsz = id.dbSizes.containsKey(name + ".db-wal") ? id.dbSizes.get(name + ".db-wal") : 0L;
                            phase = "流式解密 " + name + ".db (" + fmtSize(dsz) + ")";
                            rootDecryptDb(name + ".db", srcDir + "/" + name + ".db", srcDir + "/" + name + ".db-wal", dsz, wsz,
                                    new File(plain, name + ".db"), new File(dbDir, name + ".db-wal"), uidHash);
                        }
                        log("数据库流式解密完成");
                        phase = "解析聊天与嵌套转发引用";
                        res = QqParser.parse(plain, id.uin, id.uid);
                        if (id.uin.isEmpty() && res.profile != null) {
                            String recovered = res.profile.optString("uin", "");
                            if (!recovered.isEmpty()) id.uin = recovered;
                        }
                        int nested = res.nestedInlineResolved + res.nestedResidResolved + res.nestedPreviewResolved;
                        log("解析完成: " + res.chats.size() + " 个含媒体会话" + (nested > 0 ? ("，还原嵌套转发 " + nested + " 条") : ""));
                    } catch (Throwable dt) {
                        if (isNoSpaceError(dt)) {
                            deleteTree(plain); deleteTree(dbDir);
                            lowSpaceMode = true;
                            lowSpaceReason = "解密聊天库过程中设备空间耗尽（当前可用 " + fmtSize(work.getUsableSpace()) + "，聊天库 " + fmtSize(needDbBytes) + "）；已自动切换为低空间直扫模式，请先清理大文件或视频腾出空间后再重新扫描。";
                            log("解密触发 ENOSPC，回退到低空间直扫模式");
                            res = null;
                        } else {
                            throw dt;
                        }
                    } finally {
                        deleteTree(plain); deleteTree(dbDir);
                    }
                }
            }

            phase = "扫描 QQ 缓存文件";
            String root = activeRoot();
            File sh2 = new File(scripts, "inventory.sh");
            String s2 = "#!/system/bin/sh\n"
                    + "MEDIA=" + shEscape(root) + "\n"
                    + (QQ_MEDIA.equals(root) ? ("if [ ! -d \"$MEDIA\" ] && [ -d " + shEscape(QQ_MEDIA_ALT) + " ]; then MEDIA=" + shEscape(QQ_MEDIA_ALT) + "; fi\n") : "")
                    + "if [ ! -d \"$MEDIA\" ]; then echo INVENTORY_MISSING; exit 0; fi\n"
                    + "echo \"INVENTORY_ROOT|$MEDIA\"\n"
                    + "for d in \"$MEDIA/chatpic/chatraw\" \"$MEDIA/chatpic/chatimg\" \"$MEDIA/chatpic/chatthumb\" \"$MEDIA/shortvideo\"; do\n"
                    + "  [ -d \"$d\" ] || continue\n"
                    + "  find \"$d\" -type f 2>/dev/null | {\n"
                    + "    set --\n"
                    + "    while IFS= read -r f; do\n"
                    + "      set -- \"$@\" \"$f\"\n"
                    + "      if [ \"$#\" -ge 200 ]; then\n"
                    + "        stat -c '%s|%Y|%n' -- \"$@\" 2>/dev/null\n"
                    + "        set --\n"
                    + "      fi\n"
                    + "    done\n"
                    + "    [ \"$#\" -gt 0 ] && stat -c '%s|%Y|%n' -- \"$@\" 2>/dev/null\n"
                    + "  }\n"
                    + "done\n"
                    + "echo INVENTORY_DONE\n";
            writeText(sh2, s2);
            String out2 = runRoot(sh2.getAbsolutePath(), work);
            if (out2.contains("INVENTORY_MISSING")) throw new RuntimeException("找不到 QQ 缓存目录：" + root);
            if (!out2.contains("INVENTORY_DONE")) throw new RuntimeException("扫描 QQ 缓存失败: " + out2.trim());

            String resolvedRoot = root;
            for (String line : out2.split("\n")) {
                if (line.startsWith("INVENTORY_ROOT|")) {
                    String rr = line.substring("INVENTORY_ROOT|".length()).trim();
                    if (isAllowedRoot(rr)) resolvedRoot = rr;
                    break;
                }
            }

            phase = "整理聊天缓存分类";
            List<Inv> invs = parseInventory(out2, resolvedRoot);
            long bRaw = 0, bImg = 0, bThumb = 0, bVid = 0;
            for (Inv f : invs) {
                if ("raw".equals(f.quality)) bRaw += f.size;
                else if ("img".equals(f.quality)) bImg += f.size;
                else if ("thumb".equals(f.quality)) bThumb += f.size;
                else bVid += f.size;
            }
            log("扫描到 " + invs.size() + " 个缓存文件 (raw=" + fmtSize(bRaw) + ", img=" + fmtSize(bImg) + ", thumb=" + fmtSize(bThumb) + ", video=" + fmtSize(bVid) + ")");
            JSONObject idx = buildIndex(res, id, allIds, invs, resolvedRoot, lowSpaceMode, lowSpaceReason);
            writeText(indexFile(ctx), idx.toString());
            INDEX = idx;
            log("分类完成: " + idx.optJSONArray("chats").length() + " 个分类，共 " + fmtSize(idx.optLong("totalBytes")));
            if (DEBUG_LOG) collectDiagnostics(ctx);
            log("扫描完成");
        } catch (Throwable t) {
            lastError = t.getMessage() == null ? t.toString() : t.getMessage();
            log("失败: " + lastError);
            if (DEBUG_LOG) {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                dlog("堆栈: " + sw.toString().replace("\n", " | "));
                collectDiagnostics(ctx);
            }
        } finally {
            deleteTree(dbDir); deleteTree(uidMeta); deleteTree(plain); deleteTree(scripts);
            phase = "";
            try {
                StringBuilder sb = new StringBuilder();
                String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                sb.append("time=").append(ts).append(" error=").append(lastError == null ? "null" : lastError).append("\n");
                synchronized (LOG) { for (String l : LOG) sb.append(l).append("\n"); }
                String logText = sb.toString();
                writeText(logFile(ctx), logText);
                if (DEBUG_LOG) appendDebugLog(ctx, "scan-history.log", "\n===== " + ts + " =====\n" + logText);
            } catch (Exception ignored) {}
            RUNNING.set(false);
        }
    }

    static List<Inv> parseInventory(String out, String root) {
        Map<String, Inv> uniq = new LinkedHashMap<String, Inv>();
        if (out == null) return new ArrayList<Inv>();
        for (String line : out.split("\n")) {
            if (line.isEmpty() || line.startsWith("INVENTORY_")) continue;
            int p1 = line.indexOf('|'); if (p1 <= 0) continue;
            int p2 = line.indexOf('|', p1 + 1); if (p2 <= p1 + 1) continue;
            String ss = line.substring(0, p1), ms = line.substring(p1 + 1, p2), path = line.substring(p2 + 1);
            if (!path.startsWith(root + "/")) continue;
            long size, mtime;
            try { size = Long.parseLong(ss); mtime = Long.parseLong(ms); } catch (Exception e) { continue; }
            String rel = path.substring(root.length() + 1);
            String area = "", kind = "", quality = "";
            if (rel.startsWith("chatpic/chatraw/")) { area = "chatraw"; kind = "image"; quality = "raw"; }
            else if (rel.startsWith("chatpic/chatimg/")) { area = "chatimg"; kind = "image"; quality = "img"; }
            else if (rel.startsWith("chatpic/chatthumb/")) { area = "chatthumb"; kind = "image"; quality = "thumb"; }
            else if (rel.startsWith("shortvideo/thumbs/")) { area = "shortvideo"; kind = "video_thumb"; quality = "video_thumb"; }
            else if (rel.startsWith("shortvideo/")) { area = "shortvideo"; kind = "video"; quality = "video"; }
            else continue;
            Inv f = new Inv();
            f.rel = rel; f.path = path; f.area = area; f.kind = kind; f.quality = quality;
            f.name = rel.substring(rel.lastIndexOf('/') + 1);
            f.size = size; f.mtime = mtime;
            if ("video".equals(kind)) {
                String base = f.name;
                if (base.endsWith(".mp4")) base = base.substring(0, base.length() - 4);
                if (base.matches("[0-9a-fA-F]{32}")) f.md5 = base.toLowerCase(Locale.US);
            } else if ("video_thumb".equals(kind)) {
                int us = f.name.indexOf("_0.");
                if (us > 0) {
                    String h = f.name.substring(0, us);
                    if (h.matches("[0-9a-fA-F]{32}")) f.md5 = h.toLowerCase(Locale.US);
                }
            }
            uniq.put(rel, f);
        }
        List<Inv> list = new ArrayList<Inv>(uniq.values());
        Collections.sort(list, (a, b) -> a.rel.compareTo(b.rel));
        for (int i = 0; i < list.size(); i++) list.get(i).id = "f" + (i + 1);
        return list;
    }

    static void collectRefs(JSONArray segs, Set<String> images, Set<String> videos) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k", "");
            if ("image".equals(k) || "sticker".equals(k)) {
                String m = s.optString("md5", "").toLowerCase(Locale.US);
                if (!m.isEmpty()) images.add(m);
            } else if ("video".equals(k)) {
                String m = s.optString("md5", "").toLowerCase(Locale.US);
                if (!m.isEmpty()) videos.add(m);
            }
            JSONArray items = s.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) {
                JSONObject it = items.optJSONObject(j); if (it != null) collectRefs(it.optJSONArray("segments"), images, videos);
            }
        }
    }

    static JSONObject buildIndex(QqParser.Result res, Identity id, List<Identity> allIds, List<Inv> invs, String root) throws Exception {
        return buildIndex(res, id, allIds, invs, root, false, "");
    }

    static JSONObject buildIndex(QqParser.Result res, Identity id, List<Identity> allIds, List<Inv> invs, String root, boolean lowSpaceMode, String lowSpaceReason) throws Exception {
        Map<String, Inv> byRel = new HashMap<String, Inv>();
        Map<String, Inv> byFolderName = new HashMap<String, Inv>();
        for (Inv f : invs) {
            byRel.put(f.rel, f);
            if (f.area.startsWith("chat")) byFolderName.put(f.area + "/" + f.name, f);
        }
        List<JSONObject> chats = new ArrayList<JSONObject>();
        Map<String, Set<String>> chatFiles = new LinkedHashMap<String, Set<String>>();

        if (res != null && res.chats != null) {
            for (QqParser.ChatRefs cr : res.chats) {
                if (cr == null || cr.id == null || cr.id.isEmpty()) continue;
                String type = "c2c".equals(cr.chatType) ? "c2c" : "group";
                String name = cr.name == null ? "" : cr.name.trim();
                String peerUin = cr.peerUin == null ? "" : cr.peerUin;
                if (name.isEmpty()) name = "c2c".equals(type) ? (peerUin.isEmpty() ? cr.id : peerUin) : cr.id;
                Set<String> fileIds = new LinkedHashSet<String>();
                for (String m : cr.images) {
                    String up = m.toUpperCase(Locale.US);
                    for (String folder : new String[]{"chatraw", "chatimg", "chatthumb"}) {
                        Inv f = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, up));
                        if (f == null) f = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, m));
                        if (f != null) { f.md5 = m; addOwner(f, cr.id, fileIds); }
                    }
                }
                for (String m : cr.videos) {
                    String[] rels = {
                        "shortvideo/" + m + "/" + m + ".mp4",
                        "shortvideo/thumbs/" + m + "_0.png",
                        "shortvideo/thumbs/" + m + "_0.jpg"
                    };
                    for (String rel : rels) {
                        Inv f = byRel.get(rel);
                        if (f != null) { if (f.md5.isEmpty()) f.md5 = m; addOwner(f, cr.id, fileIds); }
                    }
                }
                if (fileIds.isEmpty()) continue;
                JSONObject co = new JSONObject();
                co.put("id", cr.id); co.put("type", type); co.put("name", name);
                if (!peerUin.isEmpty()) co.put("peerUin", peerUin);
                co.put("memberCount", cr.memberCount);
                co.put("fileIds", new JSONArray(fileIds));
                chatFiles.put(cr.id, fileIds); chats.add(co);
            }
        }

        for (Inv f : invs) {
            if (!f.md5.isEmpty() && res != null && res.mediaMeta != null) {
                QqParser.MediaMeta mm = res.mediaMeta.get(f.md5);
                if (mm != null) { f.origName = mm.origName; f.w = mm.w; f.h = mm.h; f.duration = mm.duration; }
            }
            if ("image".equals(f.kind) && !f.md5.isEmpty()) {
                String up = f.md5.toUpperCase(Locale.US);
                Inv fast = null, crisp = null;
                for (String folder : new String[]{"chatthumb", "chatimg", "chatraw"}) {
                    Inv c = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, up));
                    if (c == null) c = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, f.md5));
                    if (c != null) { fast = c; break; }
                }
                for (String folder : new String[]{"chatimg", "chatraw", "chatthumb"}) {
                    Inv c = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, up));
                    if (c == null) c = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, f.md5));
                    if (c != null) { crisp = c; break; }
                }
                if (fast != null) f.preview = fast.id;
                if (crisp != null) f.fullPreview = crisp.id;
            } else if ("video".equals(f.kind)) {
                if (!f.md5.isEmpty()) {
                    Inv t = byRel.get("shortvideo/thumbs/" + f.md5 + "_0.png");
                    if (t == null) t = byRel.get("shortvideo/thumbs/" + f.md5 + "_0.jpg");
                    if (t != null) { f.preview = t.id; f.fullPreview = t.id; }
                }
            } else if ("video_thumb".equals(f.kind) || ("image".equals(f.kind) && f.md5.isEmpty())) {
                f.preview = f.id; f.fullPreview = f.id;
            }
        }

        if (lowSpaceMode && chats.isEmpty()) {
            // In low-space cache-only mode, group cleanly by media cache area so the user can immediately clean huge videos/raws
            String[][] buckets = {
                {"area_video", "视频缓存", "video"},
                {"area_raw", "高清原图缓存", "raw"},
                {"area_img", "压缩图缓存", "img"},
                {"area_thumb", "缩略图与封面缓存", "thumb"},
            };
            for (String[] b : buckets) {
                Set<String> ids = new LinkedHashSet<String>();
                for (Inv f : invs) {
                    boolean hit = ("video".equals(b[2]) && ("video".equals(f.quality) || "video_thumb".equals(f.quality)))
                            || b[2].equals(f.quality);
                    if (hit) { f.chats.add(b[0]); ids.add(f.id); }
                }
                if (ids.isEmpty()) continue;
                JSONObject co = new JSONObject();
                co.put("id", b[0]); co.put("type", "other"); co.put("name", b[1]); co.put("memberCount", 0);
                co.put("fileIds", new JSONArray(ids));
                chatFiles.put(b[0], ids); chats.add(co);
            }
        } else {
            Set<String> otherIds = new LinkedHashSet<String>();
            for (Inv f : invs) if (f.chats.isEmpty()) otherIds.add(f.id);
            if (!otherIds.isEmpty()) {
                JSONObject other = new JSONObject();
                other.put("id", "other"); other.put("type", "other"); other.put("name", "未归属缓存"); other.put("memberCount", 0);
                other.put("fileIds", new JSONArray(otherIds));
                chatFiles.put("other", otherIds); chats.add(other);
            }
        }

        Map<String, Inv> byId = new HashMap<String, Inv>();
        for (Inv f : invs) byId.put(f.id, f);
        for (JSONObject co : chats) {
            Set<String> ids = chatFiles.get(co.getString("id"));
            long total = 0, last = 0;
            for (String fid : ids) { Inv f = byId.get(fid); if (f != null) { total += f.size; last = Math.max(last, f.mtime); } }
            co.put("fileCount", ids.size()); co.put("totalBytes", total); co.put("lastMtime", last);
        }

        JSONObject idx = new JSONObject();
        idx.put("schema", 2);
        idx.put("scannedAt", System.currentTimeMillis() / 1000);
        idx.put("lowSpace", lowSpaceMode);
        if (lowSpaceMode && lowSpaceReason != null) idx.put("lowSpaceReason", lowSpaceReason);
        JSONObject account = new JSONObject();
        account.put("uin", id == null ? "" : (id.uin.isEmpty() ? id.ntDirName : id.uin));
        account.put("nickname", (res == null || res.profile == null) ? "" : res.profile.optString("nickname", ""));
        idx.put("account", account);
        JSONArray accs = new JSONArray();
        if (allIds != null) for (Identity ai : allIds) {
            JSONObject ao = new JSONObject();
            String key = ai.uin.isEmpty() ? ai.ntDirName : ai.uin;
            ao.put("uin", key);
            ao.put("active", id != null && ai.ntDirName.equals(id.ntDirName));
            accs.put(ao);
        }
        idx.put("accounts", accs);
        idx.put("root", root);
        idx.put("testRoot", !CUSTOM_ROOT.isEmpty());
        long totalBytes = 0;
        for (Inv f : invs) totalBytes += f.size;
        idx.put("totalFiles", invs.size()); idx.put("totalBytes", totalBytes);

        JSONObject fm = new JSONObject();
        for (Inv f : invs) {
            JSONObject fo = new JSONObject();
            // Compact schema (path/name/area/kind derived from root + rel + quality to halve JSON size on 100k+ caches)
            fo.put("rel", f.rel);
            fo.put("quality", f.quality);
            fo.put("size", f.size);
            fo.put("mtime", f.mtime);
            if (!f.origName.isEmpty()) fo.put("origName", f.origName);
            if (f.w > 0 && f.h > 0) { fo.put("w", f.w); fo.put("h", f.h); }
            if (f.duration > 0) fo.put("duration", f.duration);
            if (!f.md5.isEmpty()) fo.put("md5", f.md5);
            if (!f.chats.isEmpty()) {
                JSONArray chs = new JSONArray(); for (String c : f.chats) chs.put(c);
                fo.put("chats", chs);
            }
            if (!f.preview.isEmpty()) fo.put("preview", f.preview);
            if (!f.fullPreview.isEmpty() && !f.fullPreview.equals(f.preview)) fo.put("fullPreview", f.fullPreview);
            fm.put(f.id, fo);
        }
        idx.put("files", fm);
        JSONArray ca = new JSONArray();
        for (JSONObject co : chats) ca.put(co);
        idx.put("chats", ca);
        return idx;
    }

    static Inv findChatpic(Map<String, Inv> byRel, Map<String, Inv> byFolderName, String folder, String name) {
        Inv f = byRel.get("chatpic/" + folder + "/" + name);
        if (f != null) return f;
        return byFolderName.get(folder + "/" + name);
    }

    static void addOwner(Inv f, String chatId, Set<String> fileIds) {
        f.chats.add(chatId);
        fileIds.add(f.id);
    }

    static JSONObject pruneIndex(JSONObject idx, Set<String> removedIds) throws Exception {
        if (idx == null || removedIds == null || removedIds.isEmpty()) return idx;
        JSONObject files = idx.optJSONObject("files");
        if (files == null) return idx;
        for (String fid : removedIds) files.remove(fid);

        Map<String, Map<String, String>> byMd5 = new HashMap<String, Map<String, String>>();
        Iterator<String> keys = files.keys();
        long totalBytes = 0; int totalFiles = 0;
        while (keys.hasNext()) {
            String fid = keys.next();
            JSONObject fo = files.optJSONObject(fid);
            if (fo == null) continue;
            totalFiles++;
            totalBytes += fo.optLong("size", 0);
            String md5 = fo.optString("md5", "");
            if (!md5.isEmpty()) {
                Map<String, String> qm = byMd5.get(md5);
                if (qm == null) { qm = new HashMap<String, String>(); byMd5.put(md5, qm); }
                qm.put(fo.optString("quality", ""), fid);
            }
        }
        Iterator<String> keys2 = files.keys();
        while (keys2.hasNext()) {
            String fid = keys2.next();
            JSONObject fo = files.optJSONObject(fid);
            if (fo == null) continue;
            String pv = fo.optString("preview", "");
            String fpv = fo.optString("fullPreview", "");
            boolean pvBroken = !pv.isEmpty() && !files.has(pv);
            boolean fpvBroken = !fpv.isEmpty() && !files.has(fpv);
            if (pvBroken || fpvBroken) {
                String kind = fileKind(fo);
                String md5 = fo.optString("md5", "");
                Map<String, String> qm = md5.isEmpty() ? null : byMd5.get(md5);
                if ("image".equals(kind)) {
                    String nextPv = pickQuality(qm, "thumb", "img", "raw");
                    if (nextPv.isEmpty()) nextPv = fid;
                    String nextFpv = pickQuality(qm, "img", "raw", "thumb");
                    if (nextFpv.isEmpty()) nextFpv = fid;
                    fo.put("preview", nextPv);
                    if (!nextFpv.equals(nextPv)) fo.put("fullPreview", nextFpv); else fo.remove("fullPreview");
                } else if ("video".equals(kind)) {
                    String vt = qm == null ? "" : (qm.containsKey("video_thumb") ? qm.get("video_thumb") : "");
                    if (vt != null && !vt.isEmpty()) fo.put("preview", vt); else fo.remove("preview");
                    fo.remove("fullPreview");
                }
            }
        }

        JSONArray oldChats = idx.optJSONArray("chats");
        JSONArray newChats = new JSONArray();
        if (oldChats != null) {
            for (int i = 0; i < oldChats.length(); i++) {
                JSONObject co = oldChats.optJSONObject(i); if (co == null) continue;
                JSONArray fids = co.optJSONArray("fileIds"); if (fids == null) continue;
                JSONArray kept = new JSONArray();
                long cBytes = 0, cLast = 0;
                for (int j = 0; j < fids.length(); j++) {
                    String fid = fids.optString(j, "");
                    JSONObject fo = files.optJSONObject(fid);
                    if (fo == null) continue;
                    kept.put(fid);
                    cBytes += fo.optLong("size", 0);
                    cLast = Math.max(cLast, fo.optLong("mtime", 0));
                }
                if (kept.length() == 0) continue;
                co.put("fileIds", kept);
                co.put("fileCount", kept.length());
                co.put("totalBytes", cBytes);
                co.put("lastMtime", cLast);
                newChats.put(co);
            }
        }
        idx.put("chats", newChats);
        idx.put("totalFiles", totalFiles);
        idx.put("totalBytes", totalBytes);
        return idx;
    }

    private static String pickQuality(Map<String, String> qm, String... order) {
        if (qm == null) return "";
        for (String q : order) {
            String fid = qm.get(q);
            if (fid != null && !fid.isEmpty()) return fid;
        }
        return "";
    }

    static JSONObject deleteFiles(Context ctx, JSONArray ids) throws Exception {
        JSONObject idx = loadIndex(ctx);
        if (idx == null) throw new RuntimeException("还没有扫描结果，请先扫描");
        String idxRoot = idx.optString("root", "");
        if (!isAllowedRoot(idxRoot)) throw new RuntimeException("索引缓存根目录不合法，请重新扫描");
        String curRoot = activeRoot();
        boolean rootMatch = curRoot.equals(idxRoot) || (QQ_MEDIA.equals(curRoot) && QQ_MEDIA_ALT.equals(idxRoot));
        if (!rootMatch) throw new RuntimeException("扫描结果与当前缓存目录不一致，请重新扫描");
        JSONObject files = idx.optJSONObject("files");
        if (files == null || ids == null || ids.length() == 0) throw new RuntimeException("没有选择缓存");

        File work = workDir(ctx); work.mkdirs();
        File listFile = new File(work, "delete-list.txt");
        Map<String, Long> sizeByPath = new HashMap<String, Long>();
        Map<String, String> idByPath = new HashMap<String, String>();
        StringBuilder list = new StringBuilder();
        Set<String> uniqPaths = new HashSet<String>();
        for (int i = 0; i < ids.length(); i++) {
            String fid = ids.optString(i, "");
            JSONObject fo = files.optJSONObject(fid);
            if (fo == null) continue;
            String p = filePath(idxRoot, fo);
            if (p.isEmpty() || p.indexOf('\n') >= 0 || p.indexOf('\0') >= 0) continue;
            if (!p.startsWith(idxRoot + "/")) continue;
            if (p.contains("/../") || p.endsWith("/..")) continue;
            if (uniqPaths.add(p)) {
                list.append(p).append('\n');
                sizeByPath.put(p, fo.optLong("size", 0));
                idByPath.put(p, fid);
            }
        }
        if (uniqPaths.isEmpty()) throw new RuntimeException("选择的缓存已不在当前扫描结果中，请重新扫描");
        writeText(listFile, list.toString());
        File sh = new File(work, "delete.sh");
        String script = "#!/system/bin/sh\n"
                + "ROOT=" + shEscape(idxRoot) + "\n"
                + "LIST=" + shEscape(listFile.getAbsolutePath()) + "\n"
                + "n=0\n"
                + "while IFS= read -r p; do\n"
                + "  case \"$p\" in\n"
                + "    \"$ROOT\"/*)\n"
                + "      if [ -f \"$p\" ] || [ -L \"$p\" ]; then\n"
                + "        if rm -f -- \"$p\"; then printf 'RM\\t%s\\n' \"$p\"; n=$((n+1)); fi\n"
                + "      else\n"
                + "        printf 'GONE\\t%s\\n' \"$p\"\n"
                + "      fi;;\n"
                + "  esac\n"
                + "done < \"$LIST\"\n"
                + "echo \"DELETE_DONE $n\"\n";
        writeText(sh, script);
        String out;
        try {
            out = runRoot(sh.getAbsolutePath(), work);
        } finally {
            listFile.delete();
            sh.delete();
        }
        long removedBytes = 0; int removed = 0;
        Set<String> removedIds = new HashSet<String>();
        for (String line : out.split("\n")) {
            if (line.startsWith("RM\t")) {
                String p = line.substring(3);
                Long sz = sizeByPath.get(p);
                if (sz != null) removedBytes += sz;
                String fid = idByPath.get(p);
                if (fid != null) removedIds.add(fid);
                removed++;
            } else if (line.startsWith("GONE\t")) {
                String p = line.substring(5);
                String fid = idByPath.get(p);
                if (fid != null) removedIds.add(fid);
            }
        }
        if (!out.contains("DELETE_DONE")) throw new RuntimeException("删除脚本未正常结束: " + out.trim());

        clearPreviewCache();
        clearPreviewVideo(ctx);
        if (!removedIds.isEmpty()) {
            pruneIndex(idx, removedIds);
            writeText(indexFile(ctx), idx.toString());
            INDEX = idx;
        }

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("requested", uniqPaths.size());
        o.put("deleted", removed);
        o.put("bytes", removedBytes);
        o.put("index", idx);
        return o;
    }
}
