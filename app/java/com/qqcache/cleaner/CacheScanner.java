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
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only QQ cache inventory + per-chat reference mapping + safe targeted delete. */
final class CacheScanner {
    static final String QQ_DB = "/data/user/0/com.tencent.mobileqq/databases/nt_db";
    static final String QQ_UID = "/data/user/0/com.tencent.mobileqq/files/uid";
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

    static final class Identity { String uin, uid, ntDirName, ntDirPath; long lastMod; }

    /** Find all matched QQ accounts sorted by most recently active nt_msg.db / -wal mtime descending (from QQVault v1.1.2). */
    static List<Identity> findAllIdentities(File work) throws Exception {
        File uidDir = new File(work, "uid");
        File dbDir = new File(work, "db");
        List<String[]> cands = new ArrayList<String[]>();
        File[] ufiles = uidDir.listFiles();
        if (ufiles != null) for (File f : ufiles) {
            String n = f.getName(); int i = n.indexOf("###");
            if (i > 0) cands.add(new String[]{n.substring(0, i), n.substring(i + 3)});
        }
        if (cands.isEmpty()) throw new RuntimeException("没有在 QQ 的 files/uid 里找到账号信息");
        List<String> dirNames = new ArrayList<String>();
        File[] dirs = dbDir.listFiles();
        if (dirs != null) for (File d : dirs) if (d.isDirectory() && d.getName().startsWith("nt_qq_")) dirNames.add(d.getName());
        List<Identity> found = new ArrayList<Identity>();
        Set<String> seenUin = new HashSet<String>();
        for (String[] c : cands) {
            if (!seenUin.add(c[0])) continue;
            String pathHash = md5hex(md5hex(c[1]) + "nt_kernel");
            String want = "nt_qq_" + pathHash;
            for (String dn : dirNames) if (dn.equals(want)) {
                Identity id = new Identity();
                id.uin = c[0]; id.uid = c[1]; id.ntDirName = dn;
                File ntDir = new File(dbDir, dn);
                id.ntDirPath = ntDir.getAbsolutePath();
                id.lastMod = Math.max(new File(ntDir, "nt_msg.db").lastModified(), new File(ntDir, "nt_msg.db-wal").lastModified());
                found.add(id);
                break;
            }
        }
        if (found.isEmpty() && cands.size() == 1 && dirNames.size() == 1) {
            Identity id = new Identity();
            id.uin = cands.get(0)[0]; id.uid = cands.get(0)[1]; id.ntDirName = dirNames.get(0);
            File ntDir = new File(dbDir, dirNames.get(0));
            id.ntDirPath = ntDir.getAbsolutePath();
            id.lastMod = Math.max(new File(ntDir, "nt_msg.db").lastModified(), new File(ntDir, "nt_msg.db-wal").lastModified());
            found.add(id);
        }
        if (found.isEmpty()) throw new RuntimeException("找不到与当前 QQ 账号匹配的 nt_msg.db 目录");
        Collections.sort(found, (a, b) -> Long.compare(b.lastMod, a.lastMod));
        return found;
    }

    static Identity selectIdentity(List<Identity> all, String targetUin) {
        if (targetUin != null && !targetUin.isEmpty()) {
            for (Identity id : all) if (targetUin.equals(id.uin)) return id;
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
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis(); phase = "读取 QQ 数据库（root 只读）";
        clearPreviewCache();
        File work = workDir(ctx);
        File dbDir = new File(work, "db"), uidDir = new File(work, "uid"), plain = new File(work, "plain"), scripts = new File(work, "scripts");
        try {
            work.mkdirs();
            deleteTree(dbDir); deleteTree(uidDir); deleteTree(plain); deleteTree(scripts);
            plain.mkdirs(); scripts.mkdirs();
            log("开始扫描");
            File sh1 = new File(scripts, "copy_db.sh");
            String s1 = "#!/system/bin/sh\n"
                    + "if [ ! -d " + shEscape(QQ_DB) + " ]; then echo NO_QQ_DB; exit 0; fi\n"
                    + "OUT=" + shEscape(work.getAbsolutePath()) + "\n"
                    + "rm -rf \"$OUT/db\" \"$OUT/uid\"\nmkdir -p \"$OUT/db\" \"$OUT/uid\"\n"
                    + "cp -a " + shEscape(QQ_DB) + "/. \"$OUT/db/\" 2>/dev/null || true\n"
                    + "cp -a " + shEscape(QQ_UID) + "/. \"$OUT/uid/\" 2>/dev/null || true\n"
                    + "chown -R " + Process.myUid() + ":" + Process.myUid() + " \"$OUT/db\" \"$OUT/uid\" 2>/dev/null || true\n"
                    + "chmod -R u+rwX \"$OUT/db\" \"$OUT/uid\" 2>/dev/null || true\n"
                    + "restorecon -R \"$OUT\" 2>/dev/null || true\n"
                    + "echo COPY_OK\n";
            writeText(sh1, s1);
            String out1 = runRoot(sh1.getAbsolutePath(), work);
            if (out1.contains("NO_QQ_DB")) throw new RuntimeException("找不到 QQ 数据库；请确认已安装并登录 QQ，并允许 root");
            if (!out1.contains("COPY_OK")) throw new RuntimeException("root 复制 QQ 数据库失败: " + out1.trim());
            log("数据库已复制");

            List<Identity> allIds = findAllIdentities(work);
            Identity id = selectIdentity(allIds, targetUin);
            log("识别到 " + allIds.size() + " 个账号，选中 " + id.uin + " (" + id.ntDirName + ")");

            File ntDir = new File(id.ntDirPath);
            String uidHash = md5hex(id.uid);
            for (String name : new String[]{"nt_msg", "group_info", "profile_info"}) {
                File raw = new File(ntDir, name + ".db");
                if (!raw.exists()) { log("缺失 " + name + ".db，跳过"); continue; }
                byte[] rawBytes = readAll(raw);
                String rand = SqlCipherDecrypt.readRand(rawBytes);
                if (rand == null) throw new RuntimeException("无法读取 " + name + ".db 头部随机串");
                String key = md5hex(uidHash + rand);
                File wal = new File(ntDir, name + ".db-wal");
                phase = "解密 " + name + ".db";
                SqlCipherDecrypt.decrypt(raw, wal.exists() ? wal : null, new File(plain, name + ".db"), key.getBytes(StandardCharsets.US_ASCII));
            }
            log("数据库已解密");

            phase = "解析聊天与嵌套转发引用";
            QqParser.Result res = QqParser.parse(plain, id.uin, id.uid);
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
            deleteTree(dbDir); deleteTree(uidDir); deleteTree(plain); deleteTree(scripts);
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
        account.put("uin", id.uin);
        account.put("nickname", res.profile == null ? "" : res.profile.optString("nickname", ""));
        idx.put("account", account);
        JSONArray accs = new JSONArray();
        if (allIds != null) for (Identity ai : allIds) {
            JSONObject ao = new JSONObject();
            ao.put("uin", ai.uin);
            ao.put("active", ai.uin.equals(id.uin));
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

        // Rebuild md5 -> quality -> fid lookup to repair preview pointers if a thumb/img was deleted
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

        // Recalculate chats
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
