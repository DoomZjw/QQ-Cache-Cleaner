package com.qqcache.cleaner;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.os.Process;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Streaming QQ cache scanner + SQLite index builder + safe targeted deleter.
 * Streams inventory line-by-line straight into SQLite so 500,000+ cache files never OOM.
 */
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

    static final AtomicBoolean DEL_RUNNING = new AtomicBoolean(false);
    static volatile String delPhase = "";
    static volatile int delTotal = 0;
    static volatile int delDone = 0;
    static volatile int delDeleted = 0;
    static volatile long delBytes = 0;
    static volatile String delError = null;
    static volatile JSONObject delResult = null;
    static volatile long T0 = 0;
    static volatile boolean DEBUG_LOG = false;

    private static final Pattern UID_TOKEN_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");
    private static final Pattern BEACON_PAIR_RE = Pattern.compile("\"home_uin\"\\s*:\\s*\"([0-9]{5,12})\"[^\\}]{0,120}\"uid\"\\s*:\\s*\"(u_[A-Za-z0-9_-]{18,32})\"");
    private static final Pattern UIN_UID_HASH_RE = Pattern.compile("([0-9]{5,12})###(u_[A-Za-z0-9_-]{18,32})");

    private static final Semaphore PREVIEW_SEM = new Semaphore(6);
    private static final long PREVIEW_CACHE_MAX_BYTES = 24L * 1024 * 1024;
    private static final int PREVIEW_CACHE_MAX_ITEM = 4 * 1024 * 1024;
    private static final LinkedHashMap<String, byte[]> PREVIEW_CACHE = new LinkedHashMap<String, byte[]>(96, 0.75f, true);
    private static long previewCacheBytes = 0;
    private static volatile String previewVideoSrc = "";
    private static final int ROOT_READER_POOL_SIZE = 3;
    private static final ArrayBlockingQueue<RootReader> ROOT_READERS = new ArrayBlockingQueue<RootReader>(ROOT_READER_POOL_SIZE);

    /** Persistent root helper process using exact byte-length framing to avoid per-thumbnail `su` spawn latency. */
    private static final class RootReader {
        private static final String LOOP_CMD =
                "while IFS= read -r p; do "
                + "if [ -f \"$p\" ]; then "
                + "sz=$(stat -c %s -- \"$p\" 2>/dev/null || echo -1); "
                + "case \"$sz\" in ''|*[!0-9]*) echo ERR;; *) "
                + "if [ \"$sz\" -gt 0 ] && [ \"$sz\" -le 67108864 ]; then printf 'OK %s\\n' \"$sz\"; cat -- \"$p\" 2>/dev/null; else echo ERR; fi;; esac; "
                + "else echo ERR; fi; "
                + "done";
        final java.lang.Process proc;
        final OutputStream stdin;
        final BufferedInputStream stdout;
        volatile boolean alive = true;

        RootReader() throws Exception {
            this.proc = startRootCmd(LOOP_CMD);
            this.stdin = proc.getOutputStream();
            this.stdout = new BufferedInputStream(proc.getInputStream(), 65536);
            Thread errDrain = new Thread(() -> {
                try (InputStream e = proc.getErrorStream()) {
                    byte[] b = new byte[512]; while (e.read(b) > 0) {}
                } catch (Exception ignored) {}
            }, "qqcache-rr-err");
            errDrain.setDaemon(true); errDrain.start();
        }

        byte[] read(String path) throws Exception {
            if (!alive || path == null || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) return null;
            stdin.write((path + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            String hdr = readLineAscii(stdout);
            if (hdr == null) { close(); return null; }
            if (!hdr.startsWith("OK ")) return new byte[0]; // missing or unreadable
            int sz = Integer.parseInt(hdr.substring(3).trim());
            if (sz <= 0 || sz > 64 * 1024 * 1024) { close(); return null; }
            byte[] buf = new byte[sz];
            int got = 0;
            while (got < sz) {
                int n = stdout.read(buf, got, sz - got);
                if (n < 0) { close(); return null; }
                got += n;
            }
            return buf;
        }

        void close() {
            alive = false;
            try { stdin.close(); } catch (Exception ignored) {}
            try { stdout.close(); } catch (Exception ignored) {}
            try { proc.destroy(); } catch (Exception ignored) {}
        }
    }

    private static String readLineAscii(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder(32);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 128) return null;
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    static void closeRootReaders() {
        RootReader rr;
        while ((rr = ROOT_READERS.poll()) != null) rr.close();
    }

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
    static File logFile(Context ctx) { return new File(workDir(ctx), "last-scan.log"); }
    static File previewVideoFile(Context ctx) { return new File(workDir(ctx), "preview-video.mp4"); }

    static synchronized void clearPreviewVideo(Context ctx) {
        previewVideoSrc = "";
        try { previewVideoFile(ctx).delete(); } catch (Exception ignored) {}
    }

    /** Stage a single clicked MP4 into a reusable temp file so LocalServer/VideoProvider can serve Range requests & external players. */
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
                int start = Math.max(0, old.length - 256 * 1024);
                while (start < old.length && old[start] != '\n') start++;
                if (start < old.length && old[start] == '\n') start++;
                try (FileOutputStream fo = new FileOutputStream(f, false)) { fo.write(old, start, old.length - start); }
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

    /** Zero-copy streaming decrypt from a root-owned QQ database straight into plainOut. */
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

        if (keys.zeroPages > 0 || keys.lockBypassPages > 0) {
            log(label + " 解密特殊页: zero=" + keys.zeroPages + ", lockBypass=" + keys.lockBypassPages
                    + (keys.notes.length() > 0 ? (" (" + keys.notes.toString().trim() + ")") : ""));
        }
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
                try {
                    SqlCipherDecrypt.applyWal(tmpWal, plainOut, keys);
                    if (keys.walFramesApplied > 0) log(label + " 已合入 WAL " + keys.walFramesApplied + " 帧 (" + fmtSize(walSize) + ")");
                }
                finally { tmpWal.delete(); }
            } else {
                log(label + " 跳过过大或空间不足的 WAL: " + fmtSize(walSize) + " (可用 " + fmtSize(usable) + ")");
            }
        }
    }

    /** Read a cache file as root for preview (persistent root helper pool + in-memory LRU); never writes to app storage. */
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
            byte[] data = null;
            RootReader rr = ROOT_READERS.poll();
            if (rr == null) {
                try { rr = new RootReader(); } catch (Exception ignored) { rr = null; }
            }
            if (rr != null) {
                try {
                    byte[] r = rr.read(path);
                    if (r != null && r.length > 0) data = r;
                } catch (Exception ignored) {
                    rr.close();
                    rr = null;
                }
                if (rr != null && rr.alive) {
                    if (!ROOT_READERS.offer(rr)) rr.close();
                }
            }
            if (data == null) {
                data = rootReadFileOnce(path);
            }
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
        } finally {
            PREVIEW_SEM.release();
        }
    }

    private static byte[] rootReadFileOnce(String path) throws Exception {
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
        if (code == 0) return bo.toByteArray();
        String err = new String(eb.toByteArray(), StandardCharsets.UTF_8);
        throw new RuntimeException("读取失败(" + code + "): " + (err.length() > 240 ? err.substring(0, 240) : err));
    }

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
                + "  ls -la \"$d\" 2>/dev/null | grep -E 'nt_msg|group_info|profile_info' || true\n"
                + "  ls -la \"$d\" 2>/dev/null | head -25\n"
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
            out = UID_TOKEN_RE.matcher(out).replaceAll("u_***");
            sb.append(out);
        } catch (Exception e) {
            sb.append("diag_error=").append(e.getMessage()).append("\n");
        } finally {
            deleteTree(scripts);
        }
        String text = sb.toString();
        if (debugEnabled(ctx)) {
            try { writeText(new File(debugDir(ctx), "last-diag.txt"), text); } catch (Exception ignored) {}
        }
        return text;
    }

    static boolean start(Context ctx) { return start(ctx, "", false); }
    static boolean start(Context ctx, final String targetUin) { return start(ctx, targetUin, false); }

    static boolean start(Context ctx, final String targetUin, final boolean fastCacheOnly) {
        final Context app = ctx.getApplicationContext();
        if (DEL_RUNNING.get()) return false;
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
                    String uin = n.substring(0, i).trim(), uid = n.substring(i + 3).trim();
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
        closeRootReaders();
        clearPreviewVideo(ctx);
        File work = workDir(ctx);
        File dbDir = new File(work, "db"), uidMeta = new File(work, "uid_meta"), plain = new File(work, "plain"), scripts = new File(work, "scripts");
        File tmpDbFile = new File(work, "index.db.new");
        try {
            work.mkdirs();
            deleteTree(dbDir); deleteTree(uidMeta); deleteTree(plain); deleteTree(scripts);
            tmpDbFile.delete();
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

            // Stream inventory directly into SQLite index.db.new (constant RAM even for 500,000+ files!)
            phase = "扫描 QQ 缓存文件";
            String root = activeRoot();
            File sh2 = new File(scripts, "inventory.sh");
            String s2 = "#!/system/bin/sh\n"
                    + "MEDIA=" + shEscape(root) + "\n"
                    + (QQ_MEDIA.equals(root) ? ("if [ ! -d \"$MEDIA\" ] && [ -d " + shEscape(QQ_MEDIA_ALT) + " ]; then MEDIA=" + shEscape(QQ_MEDIA_ALT) + "; fi\n") : "")
                    + "if [ ! -d \"$MEDIA\" ]; then echo INVENTORY_MISSING; exit 0; fi\n"
                    + "echo \"INVENTORY_ROOT|$MEDIA\"\n"
                    + "MODE=sh\n"
                    + "if find \"$MEDIA\" -maxdepth 0 -printf '' >/dev/null 2>&1; then MODE=printf\n"
                    + "elif printf 'a\\0' | xargs -0 -n 1 echo >/dev/null 2>&1; then MODE=xargs; fi\n"
                    + "echo \"INVENTORY_MODE|$MODE\"\n"
                    + "for d in \"$MEDIA/chatpic/chatraw\" \"$MEDIA/chatpic/chatimg\" \"$MEDIA/chatpic/chatthumb\" \"$MEDIA/shortvideo\"; do\n"
                    + "  [ -d \"$d\" ] || continue\n"
                    + "  if [ \"$MODE\" = printf ]; then\n"
                    + "    find \"$d\" -type f -printf '%s|%T@|%p\\n' 2>/dev/null\n"
                    + "  elif [ \"$MODE\" = xargs ]; then\n"
                    + "    find \"$d\" -type f -print0 2>/dev/null | xargs -0 -n 400 stat -c '%s|%Y|%n' -- 2>/dev/null\n"
                    + "  else\n"
                    + "    find \"$d\" -type f 2>/dev/null | {\n"
                    + "      set --\n"
                    + "      while IFS= read -r f; do\n"
                    + "        set -- \"$@\" \"$f\"\n"
                    + "        if [ \"$#\" -ge 200 ]; then stat -c '%s|%Y|%n' -- \"$@\" 2>/dev/null; set --; fi\n"
                    + "      done\n"
                    + "      [ \"$#\" -gt 0 ] && stat -c '%s|%Y|%n' -- \"$@\" 2>/dev/null\n"
                    + "    }\n"
                    + "  fi\n"
                    + "done\n"
                    + "echo INVENTORY_DONE\n";
            writeText(sh2, s2);
            streamInventoryToDb(ctx, sh2, root, res, id, allIds, lowSpaceMode, lowSpaceReason, tmpDbFile);
            CacheStore.installBuiltDb(ctx, tmpDbFile);
            log("扫描完成");
            if (DEBUG_LOG) {
                final Context appCtx = ctx.getApplicationContext();
                Thread dt = new Thread(() -> collectDiagnostics(appCtx), "qqcache-diag");
                dt.setDaemon(true);
                dt.start();
            }
        } catch (Throwable t) {
            tmpDbFile.delete();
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

    /** Stream inventory.sh line-by-line into a fresh SQLite DB without ever holding all files in Java RAM. */
    private static void streamInventoryToDb(Context ctx, File sh2, String initialRoot, QqParser.Result res,
                                            Identity id, List<Identity> allIds, boolean lowSpaceMode, String lowSpaceReason,
                                            File tmpDbFile) throws Exception {
        // Build compact reverse lookup ONLY for referenced MD5s
        Map<String, String> imgKeyToMd5 = new HashMap<String, String>();
        Map<String, List<String>> md5ToImgChats = new HashMap<String, List<String>>();
        Map<String, List<String>> md5ToVidChats = new HashMap<String, List<String>>();
        Map<String, QqParser.ChatRefs> chatMeta = new LinkedHashMap<String, QqParser.ChatRefs>();
        if (res != null && res.chats != null) {
            for (QqParser.ChatRefs cr : res.chats) {
                if (cr == null || cr.id == null || cr.id.isEmpty()) continue;
                chatMeta.put(cr.id, cr);
                for (String m : cr.images) {
                    List<String> list = md5ToImgChats.get(m);
                    if (list == null) {
                        list = new ArrayList<String>(2);
                        md5ToImgChats.put(m, list);
                        String up = m.toUpperCase(Locale.US);
                        imgKeyToMd5.put("raw/" + CacheName.cacheName("chatraw", up), m);
                        imgKeyToMd5.put("img/" + CacheName.cacheName("chatimg", up), m);
                        imgKeyToMd5.put("thumb/" + CacheName.cacheName("chatthumb", up), m);
                        imgKeyToMd5.put("raw/" + CacheName.cacheName("chatraw", m), m);
                        imgKeyToMd5.put("img/" + CacheName.cacheName("chatimg", m), m);
                        imgKeyToMd5.put("thumb/" + CacheName.cacheName("chatthumb", m), m);
                    }
                    list.add(cr.id);
                }
                for (String m : cr.videos) {
                    List<String> list = md5ToVidChats.get(m);
                    if (list == null) { list = new ArrayList<String>(2); md5ToVidChats.put(m, list); }
                    list.add(cr.id);
                }
                cr.images.clear();
                cr.videos.clear();
            }
        }
        Set<String> lockedSet = CacheStore.getLockedRels(ctx);
        Map<String, String[]> md5Slots = new HashMap<String, String[]>(); // md5 -> [rawId, imgId, thumbId, vidId, vthumbId]
        Map<String, long[]> chatStats = new LinkedHashMap<String, long[]>(); // chatId -> [count, bytes, lastMtime]

        SQLiteDatabase outDb = SQLiteDatabase.openOrCreateDatabase(tmpDbFile, null);
        boolean ok = false;
        try {
            execPragma(outDb, "PRAGMA synchronous=OFF");
            execPragma(outDb, "PRAGMA journal_mode=OFF");
            execPragma(outDb, "PRAGMA temp_store=FILE");
            CacheStore.createSchema(outDb);
            outDb.beginTransaction();

            SQLiteStatement insFile = outDb.compileStatement(
                    "INSERT OR IGNORE INTO files(id,rel,quality,size,mtime,month,size_tier,md5,orig_name,w,h,duration,preview,full_preview,chat_count,first_chat,locked) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
            SQLiteStatement insCf = outDb.compileStatement("INSERT OR IGNORE INTO chat_files(chat_id,file_id) VALUES(?,?)");

            SimpleDateFormat monthFmt = new SimpleDateFormat("yyyy-MM", Locale.US);
            monthFmt.setTimeZone(TimeZone.getDefault());
            Date dateBuf = new Date();
            Map<Long, String> dayMonthCache = new HashMap<Long, String>(512);

            String resolvedRoot = initialRoot;
            boolean sawDone = false, sawMissing = false;
            int seq = 0;
            long totalBytes = 0, bRaw = 0, bImg = 0, bThumb = 0, bVid = 0;

            java.lang.Process p = startRootCmd("sh " + shEscape(sh2.getAbsolutePath()));
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 65536)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    if (line.equals("INVENTORY_MISSING")) { sawMissing = true; continue; }
                    if (line.equals("INVENTORY_DONE")) { sawDone = true; continue; }
                    if (line.startsWith("INVENTORY_MODE|")) {
                        dlog("目录扫描模式: " + line.substring("INVENTORY_MODE|".length()).trim());
                        continue;
                    }
                    if (line.startsWith("INVENTORY_ROOT|")) {
                        String rr = line.substring("INVENTORY_ROOT|".length()).trim();
                        if (isAllowedRoot(rr)) resolvedRoot = rr;
                        continue;
                    }
                    int p1 = line.indexOf('|'); if (p1 <= 0) continue;
                    int p2 = line.indexOf('|', p1 + 1); if (p2 <= p1 + 1) continue;
                    String path = line.substring(p2 + 1);
                    if (!path.startsWith(resolvedRoot + "/")) continue;
                    long size, mtime;
                    try {
                        size = Long.parseLong(line.substring(0, p1));
                        String ms = line.substring(p1 + 1, p2);
                        int dot = ms.indexOf('.');
                        mtime = Long.parseLong(dot > 0 ? ms.substring(0, dot) : ms);
                    } catch (Exception e) { continue; }
                    String rel = path.substring(resolvedRoot.length() + 1);
                    String quality;
                    int slotIdx;
                    if (rel.startsWith("chatpic/chatraw/")) { quality = "raw"; slotIdx = 0; bRaw += size; }
                    else if (rel.startsWith("chatpic/chatimg/")) { quality = "img"; slotIdx = 1; bImg += size; }
                    else if (rel.startsWith("chatpic/chatthumb/")) { quality = "thumb"; slotIdx = 2; bThumb += size; }
                    else if (rel.startsWith("shortvideo/thumbs/")) { quality = "video_thumb"; slotIdx = 4; bVid += size; }
                    else if (rel.startsWith("shortvideo/")) { quality = "video"; slotIdx = 3; bVid += size; }
                    else continue;

                    seq++;
                    totalBytes += size;
                    String fid = "f" + seq;
                    int sl = rel.lastIndexOf('/');
                    String fname = sl >= 0 ? rel.substring(sl + 1) : rel;

                    String md5 = "";
                    List<String> owners = null;
                    if (slotIdx <= 2) {
                        String m = imgKeyToMd5.get(quality + "/" + fname);
                        if (m != null) { md5 = m; owners = md5ToImgChats.get(m); }
                    } else if (slotIdx == 3) {
                        String base = fname.endsWith(".mp4") ? fname.substring(0, fname.length() - 4) : fname;
                        if (base.length() == 32 && isHex32(base, 0)) {
                            md5 = base.toLowerCase(Locale.US);
                            owners = md5ToVidChats.get(md5);
                        }
                    } else if (slotIdx == 4) {
                        int us = fname.indexOf("_0.");
                        if (us == 32 && isHex32(fname, 0)) {
                            md5 = fname.substring(0, 32).toLowerCase(Locale.US);
                            owners = md5ToVidChats.get(md5);
                        }
                    }

                    String firstChat;
                    int chatCount;
                    if (owners != null && !owners.isEmpty()) {
                        firstChat = owners.get(0);
                        chatCount = owners.size();
                        for (int oi = 0; oi < owners.size(); oi++) {
                            String cid = owners.get(oi);
                            insCf.bindString(1, cid); insCf.bindString(2, fid); insCf.executeInsert();
                            bumpChatStat(chatStats, cid, size, mtime);
                        }
                    } else if (lowSpaceMode || res == null) {
                        String bucket = (slotIdx == 3 || slotIdx == 4) ? "area_video" : (slotIdx == 0 ? "area_raw" : (slotIdx == 1 ? "area_img" : "area_thumb"));
                        firstChat = bucket; chatCount = 1;
                        insCf.bindString(1, bucket); insCf.bindString(2, fid); insCf.executeInsert();
                        bumpChatStat(chatStats, bucket, size, mtime);
                    } else {
                        firstChat = "other"; chatCount = 1;
                        insCf.bindString(1, "other"); insCf.bindString(2, fid); insCf.executeInsert();
                        bumpChatStat(chatStats, "other", size, mtime);
                    }

                    String origName = ""; int w = 0, h = 0; long dur = 0;
                    if (!md5.isEmpty()) {
                        String[] slots = md5Slots.get(md5);
                        if (slots == null) { slots = new String[5]; md5Slots.put(md5, slots); }
                        slots[slotIdx] = fid;
                        if (res != null) {
                            QqParser.MediaMeta mm = res.mediaMeta.get(md5);
                            if (mm != null) { origName = mm.origName; w = mm.w; h = mm.h; dur = mm.duration; }
                        }
                    }

                    String month;
                    if (mtime > 0) {
                        Long dayKey = mtime / 86400L;
                        month = dayMonthCache.get(dayKey);
                        if (month == null) {
                            dateBuf.setTime(mtime * 1000L);
                            month = monthFmt.format(dateBuf);
                            dayMonthCache.put(dayKey, month);
                        }
                    } else month = "0000-00";
                    String pv = (slotIdx == 3) ? "" : fid;

                    insFile.bindString(1, fid);
                    insFile.bindString(2, rel);
                    insFile.bindString(3, quality);
                    insFile.bindLong(4, size);
                    insFile.bindLong(5, mtime);
                    insFile.bindString(6, month);
                    insFile.bindString(7, CacheStore.sizeTier(size));
                    insFile.bindString(8, md5);
                    insFile.bindString(9, origName);
                    insFile.bindLong(10, w);
                    insFile.bindLong(11, h);
                    insFile.bindLong(12, dur);
                    insFile.bindString(13, pv);
                    insFile.bindString(14, "");
                    insFile.bindLong(15, chatCount);
                    insFile.bindString(16, firstChat);
                    insFile.bindLong(17, lockedSet.contains(rel) ? 1L : 0L);
                    insFile.executeInsert();

                    if ((seq % 8000) == 0) {
                        phase = "扫描 QQ 缓存 (" + seq + " 项 · " + fmtSize(totalBytes) + ")";
                    }
                }
            } finally {
                try { p.destroy(); } catch (Exception ignored) {}
            }
            p.waitFor();
            if (sawMissing) throw new RuntimeException("找不到 QQ 缓存目录：" + resolvedRoot);
            if (!sawDone) throw new RuntimeException("扫描 QQ 缓存未正常结束");

            log("扫描到 " + seq + " 个缓存文件 (raw=" + fmtSize(bRaw) + ", img=" + fmtSize(bImg) + ", thumb=" + fmtSize(bThumb) + ", video=" + fmtSize(bVid) + ")");

            // Update preview/full_preview pointers for multi-quality MD5s
            phase = "建立缓存索引";
            SQLiteStatement updPv = outDb.compileStatement("UPDATE files SET preview=?, full_preview=? WHERE id=?");
            for (String[] s : md5Slots.values()) {
                // s = [raw, img, thumb, vid, vthumb]
                String fast = s[2] != null ? s[2] : (s[1] != null ? s[1] : s[0]);
                String crisp = s[1] != null ? s[1] : (s[0] != null ? s[0] : s[2]);
                if (fast != null) {
                    for (int k = 0; k < 3; k++) {
                        if (s[k] == null) continue;
                        String fpv = (crisp != null && !crisp.equals(fast)) ? crisp : "";
                        if (!fast.equals(s[k]) || !fpv.isEmpty()) {
                            updPv.bindString(1, fast); updPv.bindString(2, fpv); updPv.bindString(3, s[k]);
                            updPv.executeUpdateDelete();
                        }
                    }
                }
                if (s[3] != null && s[4] != null) {
                    updPv.bindString(1, s[4]); updPv.bindString(2, ""); updPv.bindString(3, s[3]);
                    updPv.executeUpdateDelete();
                }
            }
            md5Slots.clear();

            // Write chats table
            SQLiteStatement insChat = outDb.compileStatement("INSERT INTO chats(id,type,name,peer_uin,member_count,file_count,total_bytes,last_mtime) VALUES(?,?,?,?,?,?,?,?)");
            for (Map.Entry<String, long[]> en : chatStats.entrySet()) {
                String cid = en.getKey();
                long[] st = en.getValue();
                if (st[0] <= 0) continue;
                String type = "other", name = cid, peerUin = ""; int mc = 0;
                if ("other".equals(cid)) name = "未归属缓存";
                else if ("area_video".equals(cid)) name = "视频缓存";
                else if ("area_raw".equals(cid)) name = "高清原图缓存";
                else if ("area_img".equals(cid)) name = "压缩图缓存";
                else if ("area_thumb".equals(cid)) name = "缩略图与封面缓存";
                else {
                    QqParser.ChatRefs cr = chatMeta.get(cid);
                    if (cr != null) {
                        type = "c2c".equals(cr.chatType) ? "c2c" : "group";
                        name = (cr.name == null || cr.name.trim().isEmpty()) ? ("c2c".equals(type) && !cr.peerUin.isEmpty() ? cr.peerUin : cid) : cr.name.trim();
                        peerUin = cr.peerUin == null ? "" : cr.peerUin;
                        mc = cr.memberCount;
                    }
                }
                insChat.bindString(1, cid); insChat.bindString(2, type); insChat.bindString(3, name);
                insChat.bindString(4, peerUin); insChat.bindLong(5, mc);
                insChat.bindLong(6, st[0]); insChat.bindLong(7, st[1]); insChat.bindLong(8, st[2]);
                insChat.executeInsert();
            }

            // Write meta table
            JSONObject account = new JSONObject();
            account.put("uin", id == null ? "" : (id.uin.isEmpty() ? id.ntDirName : id.uin));
            account.put("nickname", (res == null || res.profile == null) ? "" : res.profile.optString("nickname", ""));
            JSONArray accs = new JSONArray();
            if (allIds != null) for (Identity ai : allIds) {
                JSONObject ao = new JSONObject();
                ao.put("uin", ai.uin.isEmpty() ? ai.ntDirName : ai.uin);
                ao.put("active", id != null && ai.ntDirName.equals(id.ntDirName));
                accs.put(ao);
            }
            SQLiteStatement insMeta = outDb.compileStatement("INSERT INTO meta(k,v) VALUES(?,?)");
            putMeta(insMeta, "root", resolvedRoot);
            putMeta(insMeta, "scannedAt", String.valueOf(System.currentTimeMillis() / 1000L));
            putMeta(insMeta, "lowSpace", lowSpaceMode ? "1" : "0");
            putMeta(insMeta, "lowSpaceReason", lowSpaceReason == null ? "" : lowSpaceReason);
            putMeta(insMeta, "testRoot", !CUSTOM_ROOT.isEmpty() ? "1" : "0");
            putMeta(insMeta, "accountJson", account.toString());
            putMeta(insMeta, "accountsJson", accs.toString());

            CacheStore.createIndexes(outDb);
            outDb.setTransactionSuccessful();
            outDb.endTransaction();
            execPragma(outDb, "PRAGMA journal_mode=DELETE");
            execPragma(outDb, "PRAGMA synchronous=NORMAL");
            ok = true;
            log("索引建立完成: " + chatStats.size() + " 个分类，共 " + fmtSize(totalBytes));
        } finally {
            try { if (outDb.inTransaction()) outDb.endTransaction(); } catch (Exception ignored) {}
            try { outDb.close(); } catch (Exception ignored) {}
            if (!ok) tmpDbFile.delete();
        }
    }

    private static boolean isHex32(String s, int off) {
        if (s == null || s.length() < off + 32) return false;
        for (int i = off; i < off + 32; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    private static void bumpChatStat(Map<String, long[]> map, String cid, long size, long mtime) {
        long[] st = map.get(cid);
        if (st == null) { st = new long[]{0L, 0L, 0L}; map.put(cid, st); }
        st[0]++; st[1] += size; if (mtime > st[2]) st[2] = mtime;
    }

    private static void execPragma(SQLiteDatabase db, String sql) {
        Cursor c = null;
        try {
            c = db.rawQuery(sql, null);
            if (c != null) c.moveToFirst();
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static void putMeta(SQLiteStatement st, String k, String v) {
        st.bindString(1, k); st.bindString(2, v); st.executeInsert();
    }

    static JSONObject getDeleteStatus() throws Exception {
        JSONObject o = new JSONObject();
        boolean running = DEL_RUNNING.get();
        o.put("running", running);
        o.put("phase", delPhase == null ? "" : delPhase);
        o.put("total", delTotal);
        o.put("done", delDone);
        o.put("deleted", delDeleted);
        o.put("bytes", delBytes);
        o.put("error", delError == null ? JSONObject.NULL : delError);
        if (!running && delResult != null) o.put("result", delResult);
        return o;
    }

    static boolean startDelete(Context ctx, final JSONArray ids, final boolean skipShared, final String scope, final String scopeId) {
        if (RUNNING.get()) return false;
        if (!DEL_RUNNING.compareAndSet(false, true)) return false;
        final Context app = ctx.getApplicationContext();
        delPhase = "准备清理列表…";
        delTotal = ids == null ? 0 : ids.length();
        delDone = 0;
        delDeleted = 0;
        delBytes = 0;
        delError = null;
        delResult = null;
        Thread t = new Thread(() -> {
            try {
                delResult = deleteFiles(app, ids, skipShared, scope, scopeId);
                delPhase = "清理完成";
            } catch (Throwable e) {
                delError = e.getMessage() == null ? e.toString() : e.getMessage();
                delPhase = "";
            } finally {
                DEL_RUNNING.set(false);
            }
        }, "qqcache-del");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static JSONObject deleteFiles(Context ctx, JSONArray ids, boolean skipShared, String scope, String scopeId) throws Exception {
        delPhase = "校验清理列表…";
        String idxRoot = CacheStore.getRoot(ctx);
        if (idxRoot.isEmpty()) throw new RuntimeException("还没有扫描结果，请先扫描");
        String curRoot = activeRoot();
        boolean rootMatch = curRoot.equals(idxRoot) || (QQ_MEDIA.equals(curRoot) && QQ_MEDIA_ALT.equals(idxRoot));
        if (!rootMatch) throw new RuntimeException("扫描结果与当前缓存目录不一致，请重新扫描");
        if (ids == null || ids.length() == 0) throw new RuntimeException("没有选择缓存");

        Map<String, Object[]> targets = CacheStore.collectDeleteTargets(ctx, ids, skipShared, scope, scopeId);
        if (targets.isEmpty()) throw new RuntimeException("没有可清理的未锁定缓存");
        delTotal = targets.size();
        delDone = 0;
        delDeleted = 0;
        delBytes = 0;
        delPhase = "正在删除缓存 (0 / " + delTotal + ")";

        File work = workDir(ctx); work.mkdirs();
        File listFile = new File(work, "delete-list.txt");
        StringBuilder list = new StringBuilder();
        for (String p : targets.keySet()) list.append(p).append('\n');
        writeText(listFile, list.toString());
        File sh = new File(work, "delete.sh");
        String script = "#!/system/bin/sh\n"
                + "ROOT=" + shEscape(idxRoot) + "\n"
                + "LIST=" + shEscape(listFile.getAbsolutePath()) + "\n"
                + "n=0\n"
                + "flush_batch() {\n"
                + "  if rm -f -- \"$@\" 2>/dev/null; then\n"
                + "    for x in \"$@\"; do printf 'RM\\t%s\\n' \"$x\"; n=$((n+1)); done\n"
                + "  else\n"
                + "    for x in \"$@\"; do\n"
                + "      if [ ! -e \"$x\" ] && [ ! -L \"$x\" ]; then printf 'RM\\t%s\\n' \"$x\"; n=$((n+1)); fi\n"
                + "    done\n"
                + "  fi\n"
                + "}\n"
                + "set --\n"
                + "while IFS= read -r p; do\n"
                + "  case \"$p\" in\n"
                + "    \"$ROOT\"/*)\n"
                + "      if [ -f \"$p\" ] || [ -L \"$p\" ]; then\n"
                + "        set -- \"$@\" \"$p\"\n"
                + "        if [ \"$#\" -ge 80 ]; then flush_batch \"$@\"; set --; fi\n"
                + "      else\n"
                + "        printf 'GONE\\t%s\\n' \"$p\"\n"
                + "      fi;;\n"
                + "  esac\n"
                + "done < \"$LIST\"\n"
                + "if [ \"$#\" -gt 0 ]; then flush_batch \"$@\"; fi\n"
                + "echo \"DELETE_DONE $n\"\n";
        writeText(sh, script);

        long removedBytes = 0; int removed = 0; int processed = 0;
        boolean sawDone = false;
        Set<String> removedIds = new HashSet<String>(targets.size() * 2);
        StringBuilder errTail = new StringBuilder();
        try {
            java.lang.Process p = startRootCmd("sh " + shEscape(sh.getAbsolutePath()));
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 32768)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("RM\t")) {
                        String path = line.substring(3);
                        Object[] info = targets.get(path);
                        if (info != null) { removedIds.add((String) info[0]); removedBytes += (Long) info[1]; }
                        removed++; processed++;
                    } else if (line.startsWith("GONE\t")) {
                        String path = line.substring(5);
                        Object[] info = targets.get(path);
                        if (info != null) removedIds.add((String) info[0]);
                        processed++;
                    } else if (line.startsWith("DELETE_DONE")) {
                        sawDone = true;
                    } else if (errTail.length() < 300) {
                        errTail.append(line).append(' ');
                    }
                    if ((processed & 63) == 0 || sawDone) {
                        delDone = processed;
                        delDeleted = removed;
                        delBytes = removedBytes;
                        delPhase = "正在删除缓存 (" + processed + " / " + delTotal + ")";
                    }
                }
            } finally {
                try { p.destroy(); } catch (Exception ignored) {}
            }
            p.waitFor();
        } finally {
            listFile.delete();
            sh.delete();
        }
        if (!sawDone) throw new RuntimeException("删除脚本未正常结束: " + errTail.toString().trim());

        delDone = delTotal;
        delDeleted = removed;
        delBytes = removedBytes;
        delPhase = "更新本地索引…";
        clearPreviewCache();
        closeRootReaders();
        clearPreviewVideo(ctx);
        if (!removedIds.isEmpty()) CacheStore.pruneDeleted(ctx, removedIds);

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("requested", targets.size());
        o.put("deleted", removed);
        o.put("bytes", removedBytes);
        o.put("summary", CacheStore.getSummary(ctx));
        return o;
    }
}
