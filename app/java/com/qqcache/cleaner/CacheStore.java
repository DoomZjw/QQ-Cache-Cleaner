package com.qqcache.cleaner;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * SQLite-backed index store (index.db) + persistent locked-file store (locked.txt).
 * Scales to 500,000+ QQ cache files with constant low RAM and millisecond paginated queries.
 */
final class CacheStore {
    static final long BIG_THRESHOLD = 5L * 1024 * 1024;
    static final long OLD_SECONDS = 90L * 86400L;

    private static final Object LOCK = new Object();
    private static SQLiteDatabase db = null;
    private static String dbPath = "";
    private static Set<String> lockedRels = null;

    static File dbFile(Context ctx) { return new File(CacheScanner.workDir(ctx), "index.db"); }
    static File lockedFile(Context ctx) { return new File(CacheScanner.workDir(ctx), "locked.txt"); }

    static String sizeTier(long size) {
        long KB = 1024L, MB = 1024L * 1024L;
        if (size >= 20 * MB) return "xl";
        if (size >= 5 * MB) return "lg";
        if (size >= 1 * MB) return "md";
        if (size >= 500 * KB) return "sm";
        if (size >= 100 * KB) return "xs";
        return "tiny";
    }

    static String tierLabel(String key) {
        if ("xl".equals(key)) return "20 MB 以上";
        if ("lg".equals(key)) return "5 – 20 MB";
        if ("md".equals(key)) return "1 – 5 MB";
        if ("sm".equals(key)) return "500 KB – 1 MB";
        if ("xs".equals(key)) return "100 – 500 KB";
        return "小于 100 KB";
    }

    static String qualityLabel(String q) {
        if ("raw".equals(q)) return "原图";
        if ("img".equals(q)) return "压缩图";
        if ("thumb".equals(q)) return "缩略图";
        if ("video".equals(q)) return "视频";
        if ("video_thumb".equals(q)) return "视频封面";
        return "缓存";
    }

    static String monthLabel(String key) {
        if (key == null || key.isEmpty() || "0000-00".equals(key)) return "未知时间";
        String[] p = key.split("-");
        if (p.length < 2) return key;
        try { return p[0] + "年" + Integer.parseInt(p[1]) + "月"; } catch (Exception e) { return key; }
    }

    static String fileKind(String quality) {
        if ("video".equals(quality)) return "video";
        if ("video_thumb".equals(quality)) return "video_thumb";
        return "image";
    }

    static Set<String> getLockedRels(Context ctx) {
        synchronized (LOCK) {
            if (lockedRels != null) return lockedRels;
            lockedRels = new LinkedHashSet<String>();
            File f = lockedFile(ctx);
            if (f.isFile()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) lockedRels.add(line);
                    }
                } catch (Exception ignored) {}
            }
            return lockedRels;
        }
    }

    private static void saveLockedRels(Context ctx, Set<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String r : set) sb.append(r).append('\n');
        try { CacheScanner.writeText(lockedFile(ctx), sb.toString()); } catch (Exception ignored) {}
    }

    static void closeDb() {
        synchronized (LOCK) {
            if (db != null) {
                try { db.close(); } catch (Exception ignored) {}
                db = null;
                dbPath = "";
            }
        }
    }

    static SQLiteDatabase openReadWrite(Context ctx) {
        synchronized (LOCK) {
            File f = dbFile(ctx);
            if (!f.isFile()) return null;
            if (db != null && db.isOpen() && f.getPath().equals(dbPath)) return db;
            closeDb();
            db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
            dbPath = f.getPath();
            return db;
        }
    }

    static boolean hasValidIndex(Context ctx) {
        synchronized (LOCK) {
            try {
                SQLiteDatabase d = openReadWrite(ctx);
                if (d == null) return false;
                String r = getMeta(d, "root", "");
                if (r.isEmpty()) return false;
                String cur = CacheScanner.activeRoot();
                return cur.equals(r) || (CacheScanner.QQ_MEDIA.equals(cur) && CacheScanner.QQ_MEDIA_ALT.equals(r));
            } catch (Exception e) { return false; }
        }
    }

    static String getMeta(SQLiteDatabase d, String key, String def) {
        Cursor c = null;
        try {
            c = d.rawQuery("SELECT v FROM meta WHERE k=?", new String[]{key});
            if (c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) {
        } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        return def;
    }

    static void createSchema(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)");
        d.execSQL("CREATE TABLE chats (id TEXT PRIMARY KEY, type TEXT, name TEXT, peer_uin TEXT, member_count INTEGER, file_count INTEGER, total_bytes INTEGER, last_mtime INTEGER)");
        d.execSQL("CREATE TABLE files (id TEXT PRIMARY KEY, rel TEXT UNIQUE, quality TEXT, size INTEGER, mtime INTEGER, month TEXT, size_tier TEXT, md5 TEXT, orig_name TEXT, w INTEGER, h INTEGER, duration INTEGER, preview TEXT, full_preview TEXT, chat_count INTEGER, first_chat TEXT, locked INTEGER DEFAULT 0)");
        d.execSQL("CREATE TABLE chat_files (chat_id TEXT, file_id TEXT, PRIMARY KEY(chat_id, file_id))");
    }

    static void createIndexes(SQLiteDatabase d) {
        d.execSQL("CREATE INDEX idx_files_quality ON files(quality, size DESC)");
        d.execSQL("CREATE INDEX idx_files_size ON files(size DESC)");
        d.execSQL("CREATE INDEX idx_files_mtime ON files(mtime DESC)");
        d.execSQL("CREATE INDEX idx_files_month ON files(month DESC, mtime DESC)");
        d.execSQL("CREATE INDEX idx_files_tier ON files(size_tier, size DESC)");
        d.execSQL("CREATE INDEX idx_files_md5 ON files(md5)");
        d.execSQL("CREATE INDEX idx_cf_chat ON chat_files(chat_id)");
        d.execSQL("CREATE INDEX idx_cf_file ON chat_files(file_id)");
    }

    /** Atomically swap a freshly built temp DB into index.db. */
    static void installBuiltDb(Context ctx, File tmpDb) throws Exception {
        synchronized (LOCK) {
            closeDb();
            File dst = dbFile(ctx);
            dst.delete();
            new File(dst.getPath() + "-wal").delete();
            new File(dst.getPath() + "-shm").delete();
            new File(dst.getPath() + "-journal").delete();
            if (!tmpDb.renameTo(dst)) throw new RuntimeException("无法保存扫描索引数据库");
            new File(tmpDb.getPath() + "-wal").delete();
            new File(tmpDb.getPath() + "-shm").delete();
            new File(tmpDb.getPath() + "-journal").delete();
            // Remove legacy index.json if present to save space
            new File(CacheScanner.workDir(ctx), "index.json").delete();
        }
    }

    static JSONObject getSummary(Context ctx) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) return null;
            String root = getMeta(d, "root", "");
            String cur = CacheScanner.activeRoot();
            if (!(cur.equals(root) || (CacheScanner.QQ_MEDIA.equals(cur) && CacheScanner.QQ_MEDIA_ALT.equals(root)))) return null;

            JSONObject idx = new JSONObject();
            idx.put("schema", 3);
            idx.put("root", root);
            idx.put("scannedAt", Long.parseLong(getMeta(d, "scannedAt", "0")));
            idx.put("lowSpace", "1".equals(getMeta(d, "lowSpace", "0")));
            String lsr = getMeta(d, "lowSpaceReason", "");
            if (!lsr.isEmpty()) idx.put("lowSpaceReason", lsr);
            idx.put("testRoot", "1".equals(getMeta(d, "testRoot", "0")));
            try { idx.put("account", new JSONObject(getMeta(d, "accountJson", "{}"))); } catch (Exception e) { idx.put("account", new JSONObject()); }
            try { idx.put("accounts", new JSONArray(getMeta(d, "accountsJson", "[]"))); } catch (Exception e) { idx.put("accounts", new JSONArray()); }

            long totalFiles = 0, totalBytes = 0, lockedCount = 0;
            JSONObject qBytes = new JSONObject();
            JSONObject qCounts = new JSONObject();
            try (Cursor c = d.rawQuery("SELECT quality, COUNT(*), COALESCE(SUM(size),0), COALESCE(SUM(locked),0) FROM files GROUP BY quality", null)) {
                while (c.moveToNext()) {
                    String q = c.getString(0);
                    long cnt = c.getLong(1), sz = c.getLong(2), lk = c.getLong(3);
                    totalFiles += cnt; totalBytes += sz; lockedCount += lk;
                    qBytes.put(q, sz); qCounts.put(q, cnt);
                }
            }
            idx.put("totalFiles", totalFiles);
            idx.put("totalBytes", totalBytes);
            idx.put("lockedCount", lockedCount);
            idx.put("qualityBytes", qBytes);
            idx.put("qualityCounts", qCounts);

            long cutoff = System.currentTimeMillis() / 1000L - OLD_SECONDS;
            JSONObject smart = new JSONObject();
            smart.put("big", queryCountBytes(d, "SELECT COUNT(*), COALESCE(SUM(size),0) FROM files WHERE size >= ?", new String[]{String.valueOf(BIG_THRESHOLD)}));
            smart.put("video", queryCountBytes(d, "SELECT COUNT(*), COALESCE(SUM(size),0) FROM files WHERE quality IN ('video','video_thumb')", null));
            smart.put("raw", queryCountBytes(d, "SELECT COUNT(*), COALESCE(SUM(size),0) FROM files WHERE quality = 'raw'", null));
            smart.put("old", queryCountBytes(d, "SELECT COUNT(*), COALESCE(SUM(size),0) FROM files WHERE mtime > 0 AND mtime < ?", new String[]{String.valueOf(cutoff)}));
            idx.put("smart", smart);

            JSONArray chats = new JSONArray();
            try (Cursor c = d.rawQuery("SELECT id,type,name,peer_uin,member_count,file_count,total_bytes,last_mtime FROM chats WHERE file_count > 0", null)) {
                while (c.moveToNext()) {
                    JSONObject co = new JSONObject();
                    co.put("id", c.getString(0));
                    co.put("type", c.getString(1));
                    co.put("name", c.getString(2));
                    String pu = c.isNull(3) ? "" : c.getString(3);
                    if (!pu.isEmpty()) co.put("peerUin", pu);
                    co.put("memberCount", c.getInt(4));
                    co.put("fileCount", c.getInt(5));
                    co.put("totalBytes", c.getLong(6));
                    co.put("lastMtime", c.getLong(7));
                    chats.put(co);
                }
            }
            idx.put("chats", chats);
            return idx;
        }
    }

    private static JSONObject queryCountBytes(SQLiteDatabase d, String sql, String[] args) throws Exception {
        JSONObject o = new JSONObject();
        try (Cursor c = d.rawQuery(sql, args)) {
            if (c.moveToFirst()) { o.put("count", c.getLong(0)); o.put("bytes", c.getLong(1)); }
            else { o.put("count", 0); o.put("bytes", 0); }
        }
        return o;
    }

    private static final class ScopeSql {
        String from;
        String where;
        List<String> args = new ArrayList<String>();
    }

    private static ScopeSql buildScope(String scope, String id, String qFilter) {
        ScopeSql s = new ScopeSql();
        StringBuilder w = new StringBuilder("1=1");
        if ("chat".equals(scope)) {
            s.from = "files f JOIN chat_files cf ON cf.file_id = f.id";
            w.append(" AND cf.chat_id = ?");
            s.args.add(id);
        } else {
            s.from = "files f";
            if ("big".equals(id)) {
                w.append(" AND f.size >= ?");
                s.args.add(String.valueOf(BIG_THRESHOLD));
            } else if ("video".equals(id)) {
                w.append(" AND f.quality IN ('video','video_thumb')");
            } else if ("raw".equals(id)) {
                w.append(" AND f.quality = 'raw'");
            } else if ("old".equals(id)) {
                long cutoff = System.currentTimeMillis() / 1000L - OLD_SECONDS;
                w.append(" AND f.mtime > 0 AND f.mtime < ?");
                s.args.add(String.valueOf(cutoff));
            }
        }
        if (qFilter != null && !qFilter.isEmpty() && !"all".equals(qFilter)) {
            w.append(" AND f.quality = ?");
            s.args.add(qFilter);
        }
        s.where = w.toString();
        return s;
    }

    private static String groupCol(String mode) {
        if ("size".equals(mode)) return "f.size_tier";
        if ("quality".equals(mode)) return "f.quality";
        if ("chat".equals(mode)) return "f.first_chat";
        return "f.month";
    }

    private static String groupOrder(String mode) {
        if ("size".equals(mode)) return "CASE f.size_tier WHEN 'xl' THEN 1 WHEN 'lg' THEN 2 WHEN 'md' THEN 3 WHEN 'sm' THEN 4 WHEN 'xs' THEN 5 ELSE 6 END";
        if ("quality".equals(mode)) return "CASE f.quality WHEN 'raw' THEN 1 WHEN 'video' THEN 2 WHEN 'img' THEN 3 WHEN 'thumb' THEN 4 WHEN 'video_thumb' THEN 5 ELSE 6 END";
        if ("chat".equals(mode)) return "SUM(f.size) DESC";
        return "f.month DESC";
    }

    private static String itemOrder(String mode) {
        if ("size".equals(mode) || "quality".equals(mode) || "chat".equals(mode)) return "f.size DESC, f.mtime DESC, f.id ASC";
        return "f.mtime DESC, f.size DESC, f.id ASC";
    }

    static JSONObject rowToItem(Cursor c) throws Exception {
        // cols: id, rel, quality, size, mtime, orig_name, w, h, duration, preview, full_preview, chat_count, first_chat, locked
        JSONObject o = new JSONObject();
        String rel = c.getString(1);
        String q = c.getString(2);
        o.put("id", c.getString(0));
        o.put("rel", rel);
        int sl = rel.lastIndexOf('/');
        o.put("name", sl >= 0 ? rel.substring(sl + 1) : rel);
        o.put("quality", q);
        o.put("kind", fileKind(q));
        o.put("size", c.getLong(3));
        o.put("mtime", c.getLong(4));
        String on = c.isNull(5) ? "" : c.getString(5);
        if (!on.isEmpty()) o.put("origName", on);
        int w = c.getInt(6), h = c.getInt(7);
        if (w > 0 && h > 0) { o.put("w", w); o.put("h", h); }
        long dur = c.getLong(8);
        if (dur > 0) o.put("duration", dur);
        String pv = c.isNull(9) ? "" : c.getString(9);
        if (!pv.isEmpty()) o.put("preview", pv);
        String fpv = c.isNull(10) ? "" : c.getString(10);
        if (!fpv.isEmpty()) o.put("fullPreview", fpv);
        o.put("chatCount", c.getInt(11));
        String fc = c.isNull(12) ? "" : c.getString(12);
        if (!fc.isEmpty()) o.put("firstChat", fc);
        o.put("locked", c.getInt(13) != 0);
        return o;
    }

    static JSONObject getDetail(Context ctx, String scope, String id, String mode, String qFilter, int limit) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            if (limit <= 0) limit = 24;

            // Total stats & quality counts (unfiltered by qFilter)
            ScopeSql base = buildScope(scope, id, "all");
            String[] baseArgs = base.args.toArray(new String[0]);
            long totalFiles = 0, totalBytes = 0, sharedFiles = 0, lockedFiles = 0;
            JSONObject qCounts = new JSONObject();
            try (Cursor c = d.rawQuery("SELECT f.quality, COUNT(*), COALESCE(SUM(f.size),0), COALESCE(SUM(CASE WHEN f.chat_count > 1 THEN 1 ELSE 0 END),0), COALESCE(SUM(f.locked),0) FROM " + base.from + " WHERE " + base.where + " GROUP BY f.quality", baseArgs)) {
                while (c.moveToNext()) {
                    long cnt = c.getLong(1);
                    qCounts.put(c.getString(0), cnt);
                    totalFiles += cnt;
                    totalBytes += c.getLong(2);
                    sharedFiles += c.getLong(3);
                    lockedFiles += c.getLong(4);
                }
            }
            long involvedChats = 0;
            if (!"chat".equals(scope)) {
                try (Cursor c = d.rawQuery("SELECT COUNT(DISTINCT f.first_chat) FROM " + base.from + " WHERE " + base.where, baseArgs)) {
                    if (c.moveToFirst()) involvedChats = c.getLong(0);
                }
            }

            // Chat names lookup for mode=chat
            Map<String, String> chatNames = new HashMap<String, String>();
            if ("chat".equals(mode)) {
                try (Cursor c = d.rawQuery("SELECT id, name FROM chats", null)) {
                    while (c.moveToNext()) chatNames.put(c.getString(0), c.getString(1));
                }
            }

            // Groups summary (filtered by qFilter)
            ScopeSql fs = buildScope(scope, id, qFilter);
            String gcol = groupCol(mode);
            String[] fsArgs = fs.args.toArray(new String[0]);
            JSONArray groups = new JSONArray();
            List<String> gkeys = new ArrayList<String>();
            try (Cursor c = d.rawQuery("SELECT " + gcol + " AS gk, COUNT(*), COALESCE(SUM(f.size),0), COALESCE(SUM(f.locked),0) FROM " + fs.from + " WHERE " + fs.where + " GROUP BY gk ORDER BY " + groupOrder(mode), fsArgs)) {
                while (c.moveToNext()) {
                    String gk = c.isNull(0) ? "" : c.getString(0);
                    JSONObject g = new JSONObject();
                    g.put("key", gk);
                    String label;
                    if ("size".equals(mode)) label = tierLabel(gk);
                    else if ("quality".equals(mode)) label = qualityLabel(gk);
                    else if ("chat".equals(mode)) label = chatNames.containsKey(gk) ? chatNames.get(gk) : ("other".equals(gk) || gk.isEmpty() ? "未归属缓存" : gk);
                    else label = monthLabel(gk);
                    g.put("label", label);
                    g.put("count", c.getLong(1));
                    g.put("bytes", c.getLong(2));
                    g.put("lockedCount", c.getLong(3));
                    groups.put(g);
                    gkeys.add(gk);
                }
            }

            // Populate first page of items for first 8 groups (groups beyond 8 start collapsed & lazy-load on tap)
            int preloadGroups = Math.min(groups.length(), 8);
            for (int i = 0; i < preloadGroups; i++) {
                JSONObject g = groups.getJSONObject(i);
                g.put("open", true);
                g.put("items", queryGroupItemsLocked(d, fs, gcol, gkeys.get(i), mode, 0, limit));
            }
            for (int i = preloadGroups; i < groups.length(); i++) {
                JSONObject g = groups.getJSONObject(i);
                g.put("open", false);
                g.put("items", new JSONArray());
            }

            JSONObject out = new JSONObject();
            out.put("totalFiles", totalFiles);
            out.put("totalBytes", totalBytes);
            out.put("sharedFiles", sharedFiles);
            out.put("lockedFiles", lockedFiles);
            out.put("involvedChats", involvedChats);
            out.put("qualityCounts", qCounts);
            out.put("groups", groups);
            return out;
        }
    }

    private static JSONArray queryGroupItemsLocked(SQLiteDatabase d, ScopeSql fs, String gcol, String gkey, String mode, int offset, int limit) throws Exception {
        List<String> args = new ArrayList<String>(fs.args);
        args.add(gkey);
        String sql = "SELECT f.id,f.rel,f.quality,f.size,f.mtime,f.orig_name,f.w,f.h,f.duration,f.preview,f.full_preview,f.chat_count,f.first_chat,f.locked FROM "
                + fs.from + " WHERE " + fs.where + " AND " + gcol + "=? ORDER BY " + itemOrder(mode) + " LIMIT " + limit + " OFFSET " + offset;
        JSONArray arr = new JSONArray();
        try (Cursor c = d.rawQuery(sql, args.toArray(new String[0]))) {
            while (c.moveToNext()) arr.put(rowToItem(c));
        }
        return arr;
    }

    static JSONObject getGroupItems(Context ctx, String scope, String id, String mode, String qFilter, String groupKey, int offset, int limit) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            if (limit <= 0 || limit > 200) limit = 36;
            ScopeSql fs = buildScope(scope, id, qFilter);
            JSONArray items = queryGroupItemsLocked(d, fs, groupCol(mode), groupKey, mode, Math.max(0, offset), limit);
            JSONObject out = new JSONObject();
            out.put("items", items);
            return out;
        }
    }

    /** Return all UNLOCKED file IDs + byte totals for a group, current scope, or batch of chats. */
    static JSONObject getSelectableIds(Context ctx, String scope, String id, String mode, String qFilter, String groupKey) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            JSONArray ids = new JSONArray();
            long totalBytes = 0;
            int sharedCount = 0;
            JSONObject qualityCounts = new JSONObject();
            Map<String, Integer> qm = new HashMap<String, Integer>();

            if ("batch".equals(scope)) {
                String[] cids = id.split(",");
                List<String> valid = new ArrayList<String>();
                StringBuilder ph = new StringBuilder();
                for (String c : cids) {
                    c = c.trim();
                    if (!c.isEmpty()) {
                        if (ph.length() > 0) ph.append(',');
                        ph.append('?');
                        valid.add(c);
                    }
                }
                if (valid.isEmpty()) {
                    JSONObject o = new JSONObject();
                    o.put("ids", ids); o.put("bytes", 0); o.put("count", 0); o.put("sharedCount", 0); o.put("qualityCounts", qualityCounts);
                    return o;
                }
                String sql = "SELECT DISTINCT f.id, f.size, f.quality, f.chat_count FROM files f JOIN chat_files cf ON cf.file_id = f.id WHERE f.locked = 0 AND cf.chat_id IN (" + ph + ")";
                try (Cursor c = d.rawQuery(sql, valid.toArray(new String[0]))) {
                    while (c.moveToNext()) {
                        ids.put(c.getString(0));
                        totalBytes += c.getLong(1);
                        String q = c.getString(2);
                        qm.put(q, (qm.containsKey(q) ? qm.get(q) : 0) + 1);
                        if (c.getInt(3) > 1) sharedCount++;
                    }
                }
            } else {
                ScopeSql fs = buildScope(scope, id, qFilter);
                List<String> args = new ArrayList<String>(fs.args);
                String extra = " AND f.locked = 0";
                if (groupKey != null && !groupKey.isEmpty()) {
                    extra += " AND " + groupCol(mode) + " = ?";
                    args.add(groupKey);
                }
                String sql = "SELECT f.id, f.size, f.quality, f.chat_count FROM " + fs.from + " WHERE " + fs.where + extra;
                try (Cursor c = d.rawQuery(sql, args.toArray(new String[0]))) {
                    while (c.moveToNext()) {
                        ids.put(c.getString(0));
                        totalBytes += c.getLong(1);
                        String q = c.getString(2);
                        qm.put(q, (qm.containsKey(q) ? qm.get(q) : 0) + 1);
                        if (c.getInt(3) > 1) sharedCount++;
                    }
                }
            }
            for (Map.Entry<String, Integer> en : qm.entrySet()) qualityCounts.put(en.getKey(), en.getValue());
            JSONObject o = new JSONObject();
            o.put("ids", ids);
            o.put("count", ids.length());
            o.put("bytes", totalBytes);
            o.put("sharedCount", sharedCount);
            o.put("qualityCounts", qualityCounts);
            return o;
        }
    }

    /** Look up metadata for specific file IDs (used for delete confirmation summary & preview). */
    static JSONObject getFileInfo(Context ctx, String fid) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) return null;
            String root = getMeta(d, "root", "");
            try (Cursor c = d.rawQuery("SELECT id,rel,quality,size,mtime,orig_name,w,h,duration,preview,full_preview,chat_count,first_chat,locked FROM files WHERE id=?", new String[]{fid})) {
                if (!c.moveToFirst()) return null;
                JSONObject o = rowToItem(c);
                o.put("root", root);
                o.put("path", root + "/" + o.getString("rel"));
                JSONArray chs = new JSONArray();
                try (Cursor cc = d.rawQuery("SELECT c.name FROM chat_files cf JOIN chats c ON c.id = cf.chat_id WHERE cf.file_id=?", new String[]{fid})) {
                    while (cc.moveToNext()) chs.put(cc.getString(0));
                }
                o.put("chatNames", chs);
                return o;
            }
        }
    }

    /** Resolve preview file path + root + mtime for /api/preview or /api/video. */
    static String[] resolveMediaPath(Context ctx, String fid, boolean full, boolean requireVideo) {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) return null;
            String root = getMeta(d, "root", "");
            if (root.isEmpty()) return null;
            String targetRel = "", quality = "", sizeStr = "0";
            try (Cursor c = d.rawQuery("SELECT rel, quality, preview, full_preview, size FROM files WHERE id=?", new String[]{fid})) {
                if (!c.moveToFirst()) return null;
                targetRel = c.getString(0);
                quality = c.getString(1);
                String pv = c.isNull(2) ? "" : c.getString(2);
                String fpv = c.isNull(3) ? "" : c.getString(3);
                sizeStr = String.valueOf(c.getLong(4));
                if (requireVideo) {
                    if (!"video".equals(quality)) return null;
                } else {
                    String pid = full ? (fpv.isEmpty() ? pv : fpv) : pv;
                    if (!pid.isEmpty() && !pid.equals(fid)) {
                        try (Cursor c2 = d.rawQuery("SELECT rel FROM files WHERE id=?", new String[]{pid})) {
                            if (c2.moveToFirst()) targetRel = c2.getString(0);
                        }
                    }
                }
            }
            if (targetRel.isEmpty()) return null;
            return new String[]{root, root + "/" + targetRel, sizeStr};
        }
    }

    static JSONObject setLocked(Context ctx, String fid, boolean locked) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            String rel = null;
            try (Cursor c = d.rawQuery("SELECT rel FROM files WHERE id=?", new String[]{fid})) {
                if (c.moveToFirst()) rel = c.getString(0);
            }
            if (rel == null) throw new RuntimeException("文件不在当前索引中");
            Set<String> set = getLockedRels(ctx);
            if (locked) set.add(rel); else set.remove(rel);
            saveLockedRels(ctx, set);
            d.execSQL("UPDATE files SET locked=? WHERE id=?", new Object[]{locked ? 1 : 0, fid});
            long lockedCount = 0;
            try (Cursor c = d.rawQuery("SELECT COUNT(*) FROM files WHERE locked=1", null)) {
                if (c.moveToFirst()) lockedCount = c.getLong(0);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true); o.put("id", fid); o.put("locked", locked); o.put("lockedCount", lockedCount);
            return o;
        }
    }

    /** Batch lock or unlock all files matching the current detail scope and optional quality filter. */
    static JSONObject setLockedScope(Context ctx, String scope, String id, String qFilter, boolean locked) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            ScopeSql fs = buildScope(scope, id, qFilter);
            String[] args = fs.args.toArray(new String[0]);
            List<String> targetIds = new ArrayList<String>();
            Set<String> set = getLockedRels(ctx);
            int targetVal = locked ? 1 : 0;
            try (Cursor c = d.rawQuery("SELECT DISTINCT f.id, f.rel FROM " + fs.from + " WHERE " + fs.where + " AND f.locked != " + targetVal, args)) {
                while (c.moveToNext()) {
                    targetIds.add(c.getString(0));
                    String rel = c.getString(1);
                    if (locked) set.add(rel); else set.remove(rel);
                }
            }
            if (!targetIds.isEmpty()) {
                saveLockedRels(ctx, set);
                d.beginTransaction();
                try {
                    final int CHUNK = 400;
                    for (int off = 0; off < targetIds.size(); off += CHUNK) {
                        int end = Math.min(targetIds.size(), off + CHUNK);
                        String[] idArgs = targetIds.subList(off, end).toArray(new String[0]);
                        d.execSQL("UPDATE files SET locked=" + targetVal + " WHERE id IN (" + placeholders(idArgs.length) + ")", idArgs);
                    }
                    d.setTransactionSuccessful();
                } finally {
                    d.endTransaction();
                }
            }
            long lockedCount = 0;
            try (Cursor c = d.rawQuery("SELECT COUNT(*) FROM files WHERE locked=1", null)) {
                if (c.moveToFirst()) lockedCount = c.getLong(0);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("locked", locked);
            o.put("changed", targetIds.size());
            o.put("lockedCount", lockedCount);
            return o;
        }
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) { if (i > 0) sb.append(','); sb.append('?'); }
        return sb.toString();
    }

    /** Summarize a list of candidate IDs for the delete confirm dialog (skips locked files automatically). */
    static JSONObject summarizeSelection(Context ctx, JSONArray ids, String scope, String scopeId) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果");
            int total = 0, shared = 0, lockedSkipped = 0;
            long bytes = 0, sharedBytes = 0;
            Map<String, Integer> qm = new HashMap<String, Integer>();
            List<String> uniq = new ArrayList<String>(ids.length());
            Set<String> seen = new HashSet<String>(ids.length() * 2);
            for (int i = 0; i < ids.length(); i++) {
                String fid = ids.optString(i, "");
                if (!fid.isEmpty() && seen.add(fid)) uniq.add(fid);
            }
            Set<String> batchSet = new HashSet<String>();
            if ("batch".equals(scope) && scopeId != null) {
                for (String s : scopeId.split(",")) if (!s.trim().isEmpty()) batchSet.add(s.trim());
            }
            final int CHUNK = 400;
            for (int off = 0; off < uniq.size(); off += CHUNK) {
                int end = Math.min(uniq.size(), off + CHUNK);
                String[] args = uniq.subList(off, end).toArray(new String[0]);
                String ph = placeholders(args.length);
                List<String> multiChatFids = new ArrayList<String>();
                Map<String, Long> multiChatSize = new HashMap<String, Long>();
                try (Cursor c = d.rawQuery("SELECT id, size, quality, chat_count, locked FROM files WHERE id IN (" + ph + ")", args)) {
                    while (c.moveToNext()) {
                        if (c.getInt(4) != 0) { lockedSkipped++; continue; }
                        String fid = c.getString(0);
                        long sz = c.getLong(1);
                        String q = c.getString(2);
                        int cc = c.getInt(3);
                        total++; bytes += sz;
                        qm.put(q, (qm.containsKey(q) ? qm.get(q) : 0) + 1);
                        if (cc > 1) {
                            if ("batch".equals(scope) && !batchSet.isEmpty()) {
                                multiChatFids.add(fid);
                                multiChatSize.put(fid, sz);
                            } else {
                                shared++; sharedBytes += sz;
                            }
                        }
                    }
                }
                if (!multiChatFids.isEmpty()) {
                    Set<String> outSharedSet = new HashSet<String>();
                    String[] mArgs = multiChatFids.toArray(new String[0]);
                    try (Cursor cc2 = d.rawQuery("SELECT file_id, chat_id FROM chat_files WHERE file_id IN (" + placeholders(mArgs.length) + ")", mArgs)) {
                        while (cc2.moveToNext()) {
                            if (!batchSet.contains(cc2.getString(1))) outSharedSet.add(cc2.getString(0));
                        }
                    }
                    for (String fid : outSharedSet) { shared++; sharedBytes += multiChatSize.get(fid); }
                }
            }
            JSONObject qObj = new JSONObject();
            for (Map.Entry<String, Integer> en : qm.entrySet()) qObj.put(en.getKey(), en.getValue());
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("count", total);
            o.put("bytes", bytes);
            o.put("sharedCount", shared);
            o.put("sharedBytes", sharedBytes);
            o.put("lockedSkipped", lockedSkipped);
            o.put("qualityCounts", qObj);
            return o;
        }
    }

    /** Collect delete targets (excluding locked files and optionally excluding shared files). */
    static Map<String, Object[]> collectDeleteTargets(Context ctx, JSONArray ids, boolean skipShared, String scope, String scopeId) throws Exception {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) throw new RuntimeException("还没有扫描结果，请先扫描");
            String root = getMeta(d, "root", "");
            if (!CacheScanner.isAllowedRoot(root)) throw new RuntimeException("索引缓存根目录不合法，请重新扫描");
            Set<String> lockedSet = getLockedRels(ctx);
            Set<String> batchSet = new HashSet<String>();
            if ("batch".equals(scope) && scopeId != null) {
                for (String s : scopeId.split(",")) if (!s.trim().isEmpty()) batchSet.add(s.trim());
            }
            List<String> uniq = new ArrayList<String>(ids.length());
            Set<String> seen = new HashSet<String>(ids.length() * 2);
            for (int i = 0; i < ids.length(); i++) {
                String fid = ids.optString(i, "");
                if (!fid.isEmpty() && seen.add(fid)) uniq.add(fid);
            }
            // path -> {fid, size, rel}
            Map<String, Object[]> out = new LinkedHashMap<String, Object[]>();
            final int CHUNK = 400;
            for (int off = 0; off < uniq.size(); off += CHUNK) {
                int end = Math.min(uniq.size(), off + CHUNK);
                String[] args = uniq.subList(off, end).toArray(new String[0]);
                List<Object[]> cands = new ArrayList<Object[]>();
                List<String> checkSharedFids = new ArrayList<String>();
                try (Cursor c = d.rawQuery("SELECT id, rel, size, chat_count, locked FROM files WHERE id IN (" + placeholders(args.length) + ")", args)) {
                    while (c.moveToNext()) {
                        String fid = c.getString(0);
                        String rel = c.getString(1);
                        long sz = c.getLong(2);
                        int cc = c.getInt(3);
                        boolean lk = c.getInt(4) != 0 || lockedSet.contains(rel);
                        if (lk) continue;
                        if (skipShared && cc > 1) {
                            if ("batch".equals(scope) && !batchSet.isEmpty()) {
                                checkSharedFids.add(fid);
                                cands.add(new Object[]{fid, sz, rel, Boolean.TRUE});
                            }
                            continue;
                        }
                        cands.add(new Object[]{fid, sz, rel, Boolean.FALSE});
                    }
                }
                Set<String> outSharedSet = new HashSet<String>();
                if (!checkSharedFids.isEmpty()) {
                    String[] mArgs = checkSharedFids.toArray(new String[0]);
                    try (Cursor cc2 = d.rawQuery("SELECT file_id, chat_id FROM chat_files WHERE file_id IN (" + placeholders(mArgs.length) + ")", mArgs)) {
                        while (cc2.moveToNext()) {
                            if (!batchSet.contains(cc2.getString(1))) outSharedSet.add(cc2.getString(0));
                        }
                    }
                }
                for (Object[] item : cands) {
                    String fid = (String) item[0];
                    if (Boolean.TRUE.equals(item[3]) && outSharedSet.contains(fid)) continue;
                    String rel = (String) item[2];
                    String p = root + "/" + rel;
                    if (p.indexOf('\n') >= 0 || p.indexOf('\0') >= 0 || !p.startsWith(root + "/") || p.contains("/../") || p.endsWith("/..")) continue;
                    out.put(p, new Object[]{fid, item[1], rel});
                }
            }
            return out;
        }
    }

    static String getRoot(Context ctx) {
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            return d == null ? "" : getMeta(d, "root", "");
        }
    }

    /** Remove deleted file IDs from index.db, repair preview pointers for affected md5s, and refresh chat stats. */
    static void pruneDeleted(Context ctx, Set<String> removedIds) {
        if (removedIds == null || removedIds.isEmpty()) return;
        synchronized (LOCK) {
            SQLiteDatabase d = openReadWrite(ctx);
            if (d == null) return;
            d.beginTransaction();
            try {
                Set<String> affectedMd5s = new HashSet<String>();
                Set<String> affectedChats = new HashSet<String>();
                List<String> idList = new ArrayList<String>(removedIds);
                final int CHUNK = 400;
                for (int off = 0; off < idList.size(); off += CHUNK) {
                    int end = Math.min(idList.size(), off + CHUNK);
                    String[] args = idList.subList(off, end).toArray(new String[0]);
                    String ph = placeholders(args.length);
                    try (Cursor c = d.rawQuery("SELECT DISTINCT md5 FROM files WHERE md5 != '' AND id IN (" + ph + ")", args)) {
                        while (c.moveToNext()) {
                            String m = c.isNull(0) ? "" : c.getString(0);
                            if (!m.isEmpty()) affectedMd5s.add(m);
                        }
                    }
                    try (Cursor c = d.rawQuery("SELECT DISTINCT chat_id FROM chat_files WHERE file_id IN (" + ph + ")", args)) {
                        while (c.moveToNext()) affectedChats.add(c.getString(0));
                    }
                    d.execSQL("DELETE FROM files WHERE id IN (" + ph + ")", args);
                    d.execSQL("DELETE FROM chat_files WHERE file_id IN (" + ph + ")", args);
                }
                // Repair preview pointers for affected md5s
                for (String m : affectedMd5s) {
                    Map<String, String> byQ = new HashMap<String, String>();
                    List<String[]> survivors = new ArrayList<String[]>();
                    try (Cursor c = d.rawQuery("SELECT id, quality FROM files WHERE md5=?", new String[]{m})) {
                        while (c.moveToNext()) {
                            String id = c.getString(0), q = c.getString(1);
                            byQ.put(q, id);
                            survivors.add(new String[]{id, q});
                        }
                    }
                    String fast = firstNonEmpty(byQ.get("thumb"), byQ.get("img"), byQ.get("raw"));
                    String crisp = firstNonEmpty(byQ.get("img"), byQ.get("raw"), byQ.get("thumb"));
                    String vt = byQ.get("video_thumb");
                    for (String[] sv : survivors) {
                        String id = sv[0], q = sv[1];
                        if ("video".equals(q)) {
                            d.execSQL("UPDATE files SET preview=?, full_preview='' WHERE id=?", new Object[]{vt == null ? "" : vt, id});
                        } else if ("video_thumb".equals(q)) {
                            d.execSQL("UPDATE files SET preview=?, full_preview='' WHERE id=?", new Object[]{id, id});
                        } else {
                            String pv = fast.isEmpty() ? id : fast;
                            String fpv = crisp.isEmpty() ? id : crisp;
                            d.execSQL("UPDATE files SET preview=?, full_preview=? WHERE id=?", new Object[]{pv, fpv.equals(pv) ? "" : fpv, id});
                        }
                    }
                }
                // Refresh affected chat stats
                for (String cid : affectedChats) {
                    try (Cursor c = d.rawQuery("SELECT COUNT(*), COALESCE(SUM(f.size),0), COALESCE(MAX(f.mtime),0) FROM files f JOIN chat_files cf ON cf.file_id=f.id WHERE cf.chat_id=?", new String[]{cid})) {
                        if (c.moveToFirst() && c.getLong(0) > 0) {
                            d.execSQL("UPDATE chats SET file_count=?, total_bytes=?, last_mtime=? WHERE id=?",
                                    new Object[]{c.getLong(0), c.getLong(1), c.getLong(2), cid});
                        } else {
                            d.execSQL("DELETE FROM chats WHERE id=?", new Object[]{cid});
                        }
                    }
                }
                d.setTransactionSuccessful();
            } finally {
                d.endTransaction();
            }
        }
    }

    private static String firstNonEmpty(String... xs) {
        for (String s : xs) if (s != null && !s.isEmpty()) return s;
        return "";
    }

    static String formatMonth(long mtimeSec) {
        if (mtimeSec <= 0) return "0000-00";
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM", Locale.US);
        fmt.setTimeZone(TimeZone.getDefault());
        return fmt.format(new Date(mtimeSec * 1000L));
    }
}
