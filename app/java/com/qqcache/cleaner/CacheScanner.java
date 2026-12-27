package com.qqcache.cleaner;

import android.content.Context;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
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

/** Read-only QQ cache inventory + per-chat reference mapping + safe targeted delete. */
final class CacheScanner {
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

    private static final Pattern UID_TOKEN_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");
    private static final Pattern BEACON_PAIR_RE = Pattern.compile("\"home_uin\"\\s*:\\s*\"([0-9]{5,12})\"[^\\}]{0,120}\"uid\"\\s*:\\s*\"(u_[A-Za-z0-9_-]{18,32})\"");
    private static final Pattern UIN_UID_HASH_RE = Pattern.compile("([0-9]{5,12})###(u_[A-Za-z0-9_-]{18,32})");

    // Limit concurrent root preview reads + small in-memory LRU (cleared on rescan/delete; never written to disk)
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
    static File indexFile(Context ctx) { return new File(workDir(ctx), "index.json"); }
    static File logFile(Context ctx) { return new File(workDir(ctx), "last-scan.log"); }

    static void log(String s) {
        long el = T0 > 0 ? System.currentTimeMillis() - T0 : 0;
        LOG.add("[" + el + "ms] " + s);
        if (LOG.size() > 300) LOG.remove(0);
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
            String cmd = "cat -- " + shEscape(path);
            String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
            Exception last = null;
            for (String c : cands) {
                java.lang.Process p;
                try { p = new ProcessBuilder(c, "-c", cmd).redirectErrorStream(false).start(); }
                catch (java.io.IOException e) { last = e; continue; }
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
            }
            throw new RuntimeException("找不到 su: " + last);
        } finally {
            PREVIEW_SEM.release();
        }
    }

    /** Stream a cache file (e.g. MP4 video) directly from root cat to HTTP OutputStream without buffering in RAM. */
    static void rootStreamFile(String path, OutputStream out) throws Exception {
        String cmd = "cat -- " + shEscape(path);
        String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
        Exception last = null;
        for (String c : cands) {
            java.lang.Process p;
            try { p = new ProcessBuilder(c, "-c", cmd).redirectErrorStream(false).start(); }
            catch (java.io.IOException e) { last = e; continue; }
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[32768]; int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                out.flush();
            } finally {
                try { p.destroy(); } catch (Exception ignored) {}
            }
            return;
        }
        throw new RuntimeException("找不到 su: " + last);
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

    static boolean start(Context ctx) { return start(ctx, ""); }

    static boolean start(Context ctx, final String targetUin) {
        final Context app = ctx.getApplicationContext();
        if (!RUNNING.compareAndSet(false, true)) return false;
        Thread t = new Thread(() -> runScan(app, targetUin == null ? "" : targetUin.trim()), "qqcache-scan");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static final class Identity { String uin = "", uid = "", ntDirName = "", ntDirPath = "", source = ""; long lastMod = 0; }

    /** Scan binary/text file bytes in chunks for u_... UID tokens and optional UIN pairs, matching against target nt_qq_* dirs. */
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
                // Also backfill uin if beacon pair appeared right after token
                for (Identity cur : matchedByDir.values()) {
                    if (cur.uin.isEmpty() && uinByUid.containsKey(cur.uid)) cur.uin = uinByUid.get(cur.uid);
                }
                tail = chunk.length() > 256 ? chunk.substring(chunk.length() - 256) : chunk;
            }
        } catch (Exception ignored) {}
    }

    /** Multi-source identity resolution: files/uid -> gpro*u_*.db -> beacon_db / shared_prefs / mmkv (all cryptographically verified against nt_qq_* hash). */
    static List<Identity> resolveIdentities(Map<String, Long> ntDirs, List<String> uidNames, List<String> gproNames, File fallbackDir) throws Exception {
        Set<String> targetDirs = ntDirs.keySet();
        Map<String, Identity> matched = new LinkedHashMap<String, Identity>();

        // 1. files/uid filenames (uin###u_...)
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

        // 2. gpro_v1-6_{nt_uid}.db or any u_... filename inside nt_qq_*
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

        // 3. Fallback metadata files copied by probe_uid_fallback (beacon_db, shared_prefs, small mmkv, files/uid contents)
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
            if (f.isDirectory()) {
                scanFallbackTree(f, targetDirs, matched);
            } else {
                scanFileForUids(f, targetDirs, matched, dir.getName());
            }
        }
    }

    /** Backwards-compatible helper used by tests when work/uid + work/db are already local. */
    static List<Identity> findAllIdentities(File work) throws Exception {
        File dbDir = new File(work, "db");
        File uidDir = new File(work, "uid");
        Map<String, Long> ntDirs = new LinkedHashMap<String, Long>();
        List<String> gproNames = new ArrayList<String>();
        File[] dirs = dbDir.listFiles();
        if (dirs != null) for (File d : dirs) {
            if (d.isDirectory() && d.getName().startsWith("nt_qq_")) {
                long lm = Math.max(new File(d, "nt_msg.db").lastModified(), new File(d, "nt_msg.db-wal").lastModified());
                ntDirs.put(d.getName(), lm);
                File[] inner = d.listFiles();
                if (inner != null) for (File f : inner) if (f.getName().contains("u_")) gproNames.add(f.getName());
            }
        }
        List<String> uidNames = new ArrayList<String>();
        File[] ufiles = uidDir.listFiles();
        if (ufiles != null) for (File f : ufiles) uidNames.add(f.getName());
        List<Identity> res = resolveIdentities(ntDirs, uidNames, gproNames, new File(work, "uid_meta"));
        for (Identity id : res) id.ntDirPath = new File(dbDir, id.ntDirName).getAbsolutePath();
        return res;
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

    static void runScan(Context ctx, String targetUin) {
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis(); phase = "检测 QQ 账号与数据库";
        clearPreviewCache();
        File work = workDir(ctx);
        File dbDir = new File(work, "db"), uidMeta = new File(work, "uid_meta"), plain = new File(work, "plain"), scripts = new File(work, "scripts");
        try {
            work.mkdirs();
            deleteTree(dbDir); deleteTree(uidMeta); deleteTree(plain); deleteTree(scripts);
            dbDir.mkdirs(); plain.mkdirs(); scripts.mkdirs();
            log("开始扫描");

            // Stage 1: Lightweight root probe (no giant nt_db copy!)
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
                } else if (line.startsWith("UIDF|")) {
                    uidNames.add(line.substring(5).trim());
                } else if (line.startsWith("GPRO|")) {
                    gproNames.add(line.substring(5).trim());
                }
            }
            if (ntDirs.isEmpty()) throw new RuntimeException("QQ 的 nt_db 下没有找到任何账号数据库目录");
            log("探测到 " + ntDirs.size() + " 个 nt_qq 目录，files/uid " + (uidDirExists ? (uidNames.size() + " 项") : "不存在"));

            List<Identity> allIds = resolveIdentities(ntDirs, uidNames, gproNames, null);
            if (allIds.size() < ntDirs.size()) {
                // Stage 1b: Copy ONLY small metadata sources (beacon_db, shared_prefs, small mmkv, files/uid contents) for QQ 9.3.65+ fallback
                phase = "从 QQ 配置中定位账号 UID";
                log("files/uid 未完全匹配（已匹配 " + allIds.size() + "/" + ntDirs.size() + "），启用 beacon/mmkv/shared_prefs 兜底查找");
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

            if (allIds.isEmpty()) {
                throw new RuntimeException("未能匹配到 QQ 账号 UID（找到 " + ntDirs.size() + " 个数据库目录，files/uid "
                        + (uidDirExists ? ("共 " + uidNames.size() + " 项") : "不存在")
                        + "，且在 gpro/beacon/mmkv/shared_prefs 中均未匹配到对应 UID）");
            }

            Identity id = selectIdentity(allIds, targetUin);
            log("识别到 " + allIds.size() + " 个账号，选中 " + (id.uin.isEmpty() ? id.ntDirName : id.uin) + " (来源: " + id.source + ")");

            // Stage 2: Selective copy of ONLY the 3 required DBs (+wal) from the chosen nt_qq_* dir!
            phase = "读取 QQ 数据库（root 只读）";
            File shCopy = new File(scripts, "copy_db.sh");
            String srcDir = QQ_DB + "/" + id.ntDirName;
            String sCopy = "#!/system/bin/sh\n"
                    + "SRC=" + shEscape(srcDir) + "\n"
                    + "OUT=" + shEscape(dbDir.getAbsolutePath()) + "\n"
                    + "mkdir -p \"$OUT\"\n"
                    + "for n in nt_msg.db nt_msg.db-wal group_info.db group_info.db-wal profile_info.db profile_info.db-wal; do\n"
                    + "  [ -f \"$SRC/$n\" ] && cp -f \"$SRC/$n\" \"$OUT/$n\"\n"
                    + "done\n"
                    + "chown -R " + Process.myUid() + ":" + Process.myUid() + " \"$OUT\" 2>/dev/null || true\n"
                    + "chmod -R u+rwX \"$OUT\" 2>/dev/null || true\n"
                    + "restorecon -R \"$OUT\" 2>/dev/null || true\n"
                    + "echo COPY_OK\n";
            writeText(shCopy, sCopy);
            String outCopy = runRoot(shCopy.getAbsolutePath(), work);
            if (!outCopy.contains("COPY_OK")) throw new RuntimeException("root 复制 QQ 数据库失败: " + outCopy.trim());
            log("已按需复制 3 个核心库");

            String uidHash = md5hex(id.uid);
            for (String name : new String[]{"nt_msg", "group_info", "profile_info"}) {
                File raw = new File(dbDir, name + ".db");
                if (!raw.exists()) { log("缺失 " + name + ".db，跳过"); continue; }
                String rand = SqlCipherDecrypt.readRand(raw);
                if (rand == null) throw new RuntimeException("无法读取 " + name + ".db 头部随机串");
                String key = md5hex(uidHash + rand);
                File wal = new File(dbDir, name + ".db-wal");
                phase = "解密 " + name + ".db";
                SqlCipherDecrypt.decrypt(raw, wal.exists() ? wal : null, new File(plain, name + ".db"), key.getBytes(StandardCharsets.US_ASCII));
                // Free encrypted copy right after decrypting to halve peak disk usage on huge QQ DBs
                raw.delete();
                if (wal.exists()) wal.delete();
            }
            log("数据库已解密");

            phase = "解析聊天与嵌套转发引用";
            QqParser.Result res = QqParser.parse(plain, id.uin, id.uid);
            if (id.uin.isEmpty() && res.profile != null) {
                String recovered = res.profile.optString("uin", "");
                if (!recovered.isEmpty()) id.uin = recovered;
            }
            int nested = res.nestedInlineResolved + res.nestedResidResolved + res.nestedPreviewResolved;
            log("解析完成: " + res.fullGroups.length() + " 个会话"
                    + (nested > 0 ? ("，还原嵌套转发 " + nested + " 条") : ""));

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
                    + "  find \"$d\" -type f -exec stat -c '%s|%Y|%n' {} + 2>/dev/null\n"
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
            log("扫描到 " + invs.size() + " 个缓存文件");
            JSONObject idx = buildIndex(res, id, allIds, invs, resolvedRoot);
            writeText(indexFile(ctx), idx.toString());
            INDEX = idx;
            log("分类完成: " + idx.optJSONArray("chats").length() + " 个分类，共 " + idx.optLong("totalBytes") + " 字节");
            log("扫描完成");
        } catch (Throwable t) {
            lastError = t.getMessage() == null ? t.toString() : t.getMessage();
            log("失败: " + lastError);
        } finally {
            // Security & storage hygiene: always remove temporary copied/decrypted QQ DBs immediately after scan
            deleteTree(dbDir); deleteTree(uidMeta); deleteTree(plain); deleteTree(scripts);
            phase = "";
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("time=").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new java.util.Date()))
                  .append(" error=").append(lastError == null ? "null" : lastError).append("\n");
                synchronized (LOG) { for (String l : LOG) sb.append(l).append("\n"); }
                writeText(logFile(ctx), sb.toString());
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

    static JSONObject buildIndex(QqParser.Result res, Identity id, List<Inv> invs, String root) throws Exception {
        List<Identity> single = new ArrayList<Identity>();
        single.add(id);
        return buildIndex(res, id, single, invs, root);
    }

    static JSONObject buildIndex(QqParser.Result res, Identity id, List<Identity> allIds, List<Inv> invs, String root) throws Exception {
        Map<String, Inv> byRel = new HashMap<String, Inv>();
        Map<String, Inv> byFolderName = new HashMap<String, Inv>();
        for (Inv f : invs) {
            byRel.put(f.rel, f);
            if (f.area.startsWith("chat")) byFolderName.put(f.area + "/" + f.name, f);
        }
        JSONArray full = res.fullGroups == null ? new JSONArray() : res.fullGroups;
        List<JSONObject> chats = new ArrayList<JSONObject>();
        Map<String, Set<String>> chatFiles = new LinkedHashMap<String, Set<String>>();

        for (int ci = 0; ci < full.length(); ci++) {
            JSONObject g = full.optJSONObject(ci); if (g == null) continue;
            String gid = g.optString("id", ""); if (gid.isEmpty()) continue;
            String type = g.optString("chatType", "group");
            if (!"c2c".equals(type)) type = "group";
            String name = g.optString("name", "").trim();
            String peerUin = g.optString("peerUin", "");
            if (name.isEmpty()) name = "c2c".equals(type) ? (peerUin.isEmpty() ? gid : peerUin) : gid;
            Set<String> images = new LinkedHashSet<String>(), videos = new LinkedHashSet<String>();
            JSONArray msgs = g.optJSONArray("messages");
            if (msgs != null) for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i); if (m != null) collectRefs(m.optJSONArray("segments"), images, videos);
            }
            Set<String> fileIds = new LinkedHashSet<String>();
            for (String m : images) {
                String up = m.toUpperCase(Locale.US);
                for (String folder : new String[]{"chatraw", "chatimg", "chatthumb"}) {
                    Inv f = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, up));
                    if (f == null) f = findChatpic(byRel, byFolderName, folder, CacheName.cacheName(folder, m));
                    if (f != null) { f.md5 = m; addOwner(f, gid, fileIds); }
                }
            }
            for (String m : videos) {
                String[] rels = {
                    "shortvideo/" + m + "/" + m + ".mp4",
                    "shortvideo/thumbs/" + m + "_0.png",
                    "shortvideo/thumbs/" + m + "_0.jpg"
                };
                for (String rel : rels) {
                    Inv f = byRel.get(rel);
                    if (f != null) { if (f.md5.isEmpty()) f.md5 = m; addOwner(f, gid, fileIds); }
                }
            }
            if (fileIds.isEmpty()) continue;
            JSONObject co = new JSONObject();
            co.put("id", gid); co.put("type", type); co.put("name", name);
            if (!peerUin.isEmpty()) co.put("peerUin", peerUin);
            int mcnt = g.optInt("memberCount", 0);
            if (mcnt == 0) {
                JSONArray mems = g.optJSONArray("members");
                if (mems != null) mcnt = mems.length();
            }
            co.put("memberCount", mcnt);
            co.put("fileIds", new JSONArray(fileIds));
            chatFiles.put(gid, fileIds); chats.add(co);
        }

        // Attach metadata + preview (fast thumb) + fullPreview (crisp lightbox)
        for (Inv f : invs) {
            if (!f.md5.isEmpty() && res.mediaMeta != null) {
                QqParser.MediaMeta mm = res.mediaMeta.get(f.md5);
                if (mm != null) {
                    f.origName = mm.origName; f.w = mm.w; f.h = mm.h; f.duration = mm.duration;
                }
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

        // unattributed pseudo-chat
        Set<String> otherIds = new LinkedHashSet<String>();
        for (Inv f : invs) if (f.chats.isEmpty()) otherIds.add(f.id);
        if (!otherIds.isEmpty()) {
            JSONObject other = new JSONObject();
            other.put("id", "other"); other.put("type", "other"); other.put("name", "未归属缓存"); other.put("memberCount", 0);
            other.put("fileIds", new JSONArray(otherIds));
            chatFiles.put("other", otherIds); chats.add(other);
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
        JSONObject account = new JSONObject();
        account.put("uin", id.uin.isEmpty() ? id.ntDirName : id.uin);
        account.put("nickname", res.profile == null ? "" : res.profile.optString("nickname", ""));
        idx.put("account", account);
        JSONArray accs = new JSONArray();
        if (allIds != null) for (Identity ai : allIds) {
            JSONObject ao = new JSONObject();
            String key = ai.uin.isEmpty() ? ai.ntDirName : ai.uin;
            ao.put("uin", key);
            ao.put("active", ai.ntDirName.equals(id.ntDirName));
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
            fo.put("rel", f.rel); fo.put("path", f.path); fo.put("name", f.name);
            if (!f.origName.isEmpty()) fo.put("origName", f.origName);
            if (f.w > 0 && f.h > 0) { fo.put("w", f.w); fo.put("h", f.h); }
            if (f.duration > 0) fo.put("duration", f.duration);
            fo.put("area", f.area); fo.put("kind", f.kind); fo.put("quality", f.quality);
            fo.put("size", f.size); fo.put("mtime", f.mtime);
            if (!f.md5.isEmpty()) fo.put("md5", f.md5);
            JSONArray chs = new JSONArray(); for (String c : f.chats) chs.put(c);
            fo.put("chats", chs);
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

    /** Remove deleted file IDs from the in-memory index, repair preview links, and recalc all chat/global stats. */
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
                String kind = fo.optString("kind", "");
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
            String p = fo.optString("path", "");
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
