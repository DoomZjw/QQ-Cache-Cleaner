package com.qqcache.cleaner;

import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Low-memory streaming parser for decrypted QQ NT databases (handles 4+ GB nt_msg.db without OOM).
 * Extracts only per-chat media MD5 sets, nested-forward MD5 indexes, and optional filenames/dimensions.
 */
final class QqParser {
    private static final Pattern HEX_FILE_RE = Pattern.compile("(?i)^[0-9a-f]{32}(\\.[a-z0-9]{1,5})?$");
    private static final Pattern XML_BRIEF_RE = Pattern.compile("brief=\"([^\"]*)\"");
    private static final Pattern XML_TITLE_RE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);
    private static final Pattern XML_RESID_RE = Pattern.compile("(?:m_resid|resid|m_fileName)=\"([^\"]+)\"");

    static final class MediaMeta {
        String origName = "";
        int w = 0, h = 0;
        long duration = 0;
    }

    static final class ChatRefs {
        final String id;
        final String chatType;
        String name = "";
        String peerUin = "";
        int memberCount = 0;
        final Set<String> images = new LinkedHashSet<String>();
        final Set<String> videos = new LinkedHashSet<String>();
        final Set<String> pendingResids = new HashSet<String>();
        final Set<String> pendingPreviews = new HashSet<String>();
        ChatRefs(String id, String chatType) { this.id = id; this.chatType = chatType; }
    }

    static final class FwdMedia {
        final Set<String> images = new HashSet<String>();
        final Set<String> videos = new HashSet<String>();
        final Set<String> childResids = new HashSet<String>();
        final Set<String> childPreviews = new HashSet<String>();
        boolean isEmpty() { return images.isEmpty() && videos.isEmpty() && childResids.isEmpty() && childPreviews.isEmpty(); }
        boolean sameAs(FwdMedia o) {
            return o != null && images.equals(o.images) && videos.equals(o.videos)
                    && childResids.equals(o.childResids) && childPreviews.equals(o.childPreviews);
        }
    }

    private static final FwdMedia AMBIGUOUS_FWD = new FwdMedia();

    static final class Result {
        JSONObject profile;
        final List<ChatRefs> chats = new ArrayList<ChatRefs>();
        final Map<String, FwdMedia> forwardByResid = new HashMap<String, FwdMedia>();
        final Map<String, FwdMedia> forwardByPreview = new HashMap<String, FwdMedia>();
        final Map<String, MediaMeta> mediaMeta = new HashMap<String, MediaMeta>();
        int nestedInlineResolved = 0;
        int nestedResidResolved = 0;
        int nestedPreviewResolved = 0;
    }

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    static String hex(byte[] b) {
        return b == null ? "" : hexSlice(b, 0, b.length);
    }

    static String hexSlice(byte[] b, int off, int len) {
        if (b == null || len <= 0) return "";
        char[] out = new char[len * 2];
        for (int i = 0; i < len; i++) {
            int v = b[off + i] & 0xff;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0f];
        }
        return new String(out);
    }

    private static void recordMeta(Result res, String md5, String name, int w, int h, long dur) {
        if (res == null || md5 == null || md5.isEmpty()) return;
        String cleanName = (name == null) ? "" : name.trim();
        // Skip generic 32-hex md5 filenames to keep memory & index compact
        if (!cleanName.isEmpty() && HEX_FILE_RE.matcher(cleanName).matches()) cleanName = "";
        if (cleanName.isEmpty() && w <= 0 && h <= 0 && dur <= 0) return;
        MediaMeta mm = res.mediaMeta.get(md5);
        if (mm == null) {
            if (res.mediaMeta.size() > 150000) return; // safety cap on huge DBs
            mm = new MediaMeta();
            res.mediaMeta.put(md5, mm);
        }
        if (mm.origName.isEmpty() && !cleanName.isEmpty()) mm.origName = cleanName;
        if (mm.w == 0 && w > 0) mm.w = w;
        if (mm.h == 0 && h > 0) mm.h = h;
        if (mm.duration == 0 && dur > 0) mm.duration = dur;
    }

    private static String unescapeXml(String s) {
        return s.replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'");
    }

    private static String buildPreviewKey(String title, String summary, List<String> preview) {
        if (preview == null || preview.size() < 2) return null;
        StringBuilder norm = new StringBuilder();
        StringBuilder meaningful = new StringBuilder();
        for (int i = 0; i < preview.size() && i < 4; i++) {
            String line = preview.get(i).trim();
            if (line.isEmpty()) continue;
            norm.append(line).append('\n');
            int colon = line.indexOf(':');
            if (colon < 0) colon = line.indexOf('：');
            String body = (colon >= 0 && colon < 24) ? line.substring(colon + 1) : line;
            body = body.replace("[图片]", "").replace("[视频]", "").replace("[聊天记录]", "").replace("[表情]", "").replace("[动画表情]", "").trim();
            meaningful.append(body);
        }
        if (meaningful.length() < 8) return null;
        return (title == null ? "" : title.trim()) + "|" + (summary == null ? "" : summary.trim()) + "|" + norm;
    }

    private static void indexForward(String resid, String previewKey, FwdMedia fm, Result res) {
        if (fm == null || fm.isEmpty() || res == null) return;
        if (resid != null && !resid.isEmpty() && !res.forwardByResid.containsKey(resid)) {
            res.forwardByResid.put(resid, fm);
        }
        if (previewKey != null) {
            FwdMedia existing = res.forwardByPreview.get(previewKey);
            if (existing == null) res.forwardByPreview.put(previewKey, fm);
            else if (existing != AMBIGUOUS_FWD && !existing.sameAs(fm)) res.forwardByPreview.put(previewKey, AMBIGUOUS_FWD);
        }
    }

    private static void scanContent(List<ProtoReader.Field> sfs, byte[] forwardBlob, List<ProtoReader.Field> nested40900,
                                    Set<String> outImgs, Set<String> outVids, Set<String> outResids, Set<String> outPreviews,
                                    Result res, int depth) {
        Map<Integer, List<ProtoReader.Field>> m = ProtoReader.byNum(sfs);
        long ct = ProtoReader.num(m, 45002, -1);
        try {
            if (ct == 2) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                if (md5f != null && md5f.b != null && md5f.b.length > 0) {
                    String md5 = hex(md5f.b);
                    outImgs.add(md5);
                    recordMeta(res, md5, ProtoReader.str(m, 45402, ""), (int) ProtoReader.num(m, 45411, 0), (int) ProtoReader.num(m, 45412, 0), 0);
                }
            } else if (ct == 5) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                if (md5f != null && md5f.b != null && md5f.b.length > 0) {
                    String md5 = hex(md5f.b);
                    outVids.add(md5);
                    recordMeta(res, md5, ProtoReader.str(m, 45402, ""), (int) ProtoReader.num(m, 45411, 0), (int) ProtoReader.num(m, 45412, 0), ProtoReader.num(m, 45415, 0));
                }
            } else if (ct == 11) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                if (md5f != null && md5f.b != null && md5f.b.length > 0) {
                    String md5 = hex(md5f.b);
                    outImgs.add(md5);
                }
            } else if (ct == 10 || ct == 16) {
                String resid = "", title = "", summary = "";
                List<String> preview = new ArrayList<String>();
                if (ct == 10) {
                    String metaStr = ProtoReader.str(m, 47901, "");
                    resid = ProtoReader.str(m, 47904, "");
                    if (!metaStr.isEmpty()) {
                        try {
                            JSONObject meta = new JSONObject(metaStr);
                            JSONObject detail = meta.optJSONObject("meta") instanceof JSONObject
                                    ? meta.optJSONObject("meta").optJSONObject("detail") : null;
                            if (detail != null) {
                                JSONArray pv = detail.optJSONArray("news");
                                if (pv != null) for (int i = 0; i < pv.length(); i++) {
                                    JSONObject n = pv.optJSONObject(i);
                                    if (n != null && n.has("text")) preview.add(n.optString("text"));
                                }
                                if (resid.isEmpty()) resid = detail.optString("resid", "");
                                if (resid.isEmpty()) resid = detail.optString("m_resid", "");
                                if (resid.isEmpty()) resid = detail.optString("uniseq", "");
                                if (resid.isEmpty()) resid = detail.optString("fileName", "");
                                summary = detail.optString("summary", "");
                            }
                            title = meta.optString("desc", "");
                            if (title.isEmpty()) title = meta.optString("prompt", "");
                        } catch (Exception ignored) {}
                    }
                } else {
                    String xml = ProtoReader.str(m, 48602, "");
                    resid = ProtoReader.str(m, 48601, "");
                    if (!xml.isEmpty()) {
                        Matcher bm = XML_BRIEF_RE.matcher(xml);
                        if (bm.find()) summary = unescapeXml(bm.group(1));
                        Matcher tm = XML_TITLE_RE.matcher(xml);
                        List<String> titles = new ArrayList<String>();
                        while (tm.find()) {
                            String tx = unescapeXml(tm.group(1)).trim();
                            if (!tx.isEmpty()) titles.add(tx);
                        }
                        if (!titles.isEmpty()) {
                            title = titles.get(0);
                            for (int i = 1; i < titles.size(); i++) preview.add(titles.get(i));
                        }
                        if (resid.isEmpty()) {
                            Matcher rm = XML_RESID_RE.matcher(xml);
                            if (rm.find()) resid = rm.group(1);
                        }
                    }
                }
                String pk = buildPreviewKey(title, summary, preview);
                List<ProtoReader.Field> fwdFields = null;
                boolean isInline = false;
                if (forwardBlob != null && forwardBlob.length > 0) {
                    try { fwdFields = ProtoReader.parse(forwardBlob); } catch (Exception ignored) {}
                } else if (nested40900 != null && !nested40900.isEmpty()) {
                    fwdFields = nested40900;
                    isInline = true;
                }
                if (fwdFields != null && !fwdFields.isEmpty() && depth < 6) {
                    FwdMedia fm = new FwdMedia();
                    scan40900Fields(fwdFields, fm.images, fm.videos, fm.childResids, fm.childPreviews, res, depth + 1);
                    if (!fm.isEmpty()) {
                        if (isInline) res.nestedInlineResolved++;
                        outImgs.addAll(fm.images);
                        outVids.addAll(fm.videos);
                        outResids.addAll(fm.childResids);
                        outPreviews.addAll(fm.childPreviews);
                        indexForward(resid.trim(), pk, fm, res);
                    }
                } else {
                    if (!resid.trim().isEmpty()) outResids.add(resid.trim());
                    if (pk != null) outPreviews.add(pk);
                }
            }
        } catch (Exception ignored) {}
    }

    /** Zero-allocation protobuf fast scanner for QQ message blobs (skips ~90% text rows without allocating any objects). */
    static void scanMsgBody(byte[] blob, byte[] fwdBlob, ChatRefs target, Result res) {
        if (blob == null || blob.length < 16) return;
        int i = 0, n = blob.length;
        try {
            while (i < n) {
                long tag = 0; int sh = 0;
                while (i < n) {
                    int b = blob[i++] & 0xff;
                    tag |= (long) (b & 0x7f) << sh;
                    if ((b & 0x80) == 0) break;
                    sh += 7; if (sh > 63) return;
                }
                int num = (int) (tag >>> 3), wire = (int) (tag & 7);
                if (num <= 0) return;
                if (wire == 0) {
                    while (i < n && (blob[i++] & 0x80) != 0) {}
                } else if (wire == 1) {
                    i += 8;
                } else if (wire == 5) {
                    i += 4;
                } else if (wire == 2) {
                    long flen = 0; sh = 0;
                    while (i < n) {
                        int b = blob[i++] & 0xff;
                        flen |= (long) (b & 0x7f) << sh;
                        if ((b & 0x80) == 0) break;
                        sh += 7; if (sh > 35) return;
                    }
                    int len = (int) flen;
                    if (len < 0 || i + len > n) return;
                    if (num == 40800 && len >= 12) {
                        scanContentSlice(blob, i, i + len, fwdBlob, target, res);
                    }
                    i += len;
                } else {
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    private static void scanContentSlice(byte[] buf, int start, int end, byte[] fwdBlob, ChatRefs target, Result res) {
        long ct = -1;
        int md5Off = -1, md5Len = 0;
        int nameOff = -1, nameLen = 0;
        int w = 0, h = 0;
        long dur = 0;
        int i = start;
        while (i < end) {
            long tag = 0; int sh = 0;
            while (i < end) {
                int b = buf[i++] & 0xff;
                tag |= (long) (b & 0x7f) << sh;
                if ((b & 0x80) == 0) break;
                sh += 7; if (sh > 63) return;
            }
            int num = (int) (tag >>> 3), wire = (int) (tag & 7);
            if (num <= 0) return;
            if (wire == 0) {
                long v = 0; sh = 0;
                while (i < end) {
                    int b = buf[i++] & 0xff;
                    v |= (long) (b & 0x7f) << sh;
                    if ((b & 0x80) == 0) break;
                    sh += 7; if (sh > 63) return;
                }
                if (num == 45002) {
                    ct = v;
                    // Fast reject plain text/system/emoji messages right away!
                    if (ct != 2 && ct != 5 && ct != 11 && ct != 10 && ct != 16) return;
                } else if (num == 45411) w = (int) v;
                else if (num == 45412) h = (int) v;
                else if (num == 45415) dur = v;
            } else if (wire == 1) {
                i += 8;
            } else if (wire == 5) {
                i += 4;
            } else if (wire == 2) {
                long flen = 0; sh = 0;
                while (i < end) {
                    int b = buf[i++] & 0xff;
                    flen |= (long) (b & 0x7f) << sh;
                    if ((b & 0x80) == 0) break;
                    sh += 7; if (sh > 35) return;
                }
                int len = (int) flen;
                if (len < 0 || i + len > end) return;
                if (num == 45406 && md5Off < 0) { md5Off = i; md5Len = len; }
                else if (num == 45402 && nameOff < 0) { nameOff = i; nameLen = len; }
                i += len;
            } else {
                return;
            }
        }
        if (ct == 2 || ct == 5 || ct == 11) {
            if (md5Off >= 0 && md5Len > 0) {
                String md5 = hexSlice(buf, md5Off, md5Len);
                if (ct == 5) target.videos.add(md5); else target.images.add(md5);
                if (ct != 11 && (nameLen > 0 || w > 0 || h > 0 || dur > 0)) {
                    String orig = nameLen > 0 ? new String(buf, nameOff, nameLen, java.nio.charset.StandardCharsets.UTF_8) : "";
                    recordMeta(res, md5, orig, w, h, ct == 5 ? dur : 0);
                }
            }
        } else if (ct == 10 || ct == 16) {
            byte[] slice = java.util.Arrays.copyOfRange(buf, start, end);
            scanContent(ProtoReader.parse(slice), fwdBlob, null, target.images, target.videos, target.pendingResids, target.pendingPreviews, res, 0);
        }
    }

    private static void scan40900Fields(List<ProtoReader.Field> outer,
                                        Set<String> outImgs, Set<String> outVids, Set<String> outResids, Set<String> outPreviews,
                                        Result res, int depth) {
        if (outer == null || outer.isEmpty() || depth > 6) return;
        try {
            for (ProtoReader.Field f : outer) {
                if (f.num != 40900 || f.b == null) continue;
                List<ProtoReader.Field> cf = ProtoReader.parse(f.b);
                Map<Integer, List<ProtoReader.Field>> cd = ProtoReader.byNum(cf);
                List<ProtoReader.Field> child40900 = cd.get(40900);
                for (ProtoReader.Field k : cf) {
                    if (k.num != 40800 || k.b == null) continue;
                    scanContent(ProtoReader.parse(k.b), null, child40900, outImgs, outVids, outResids, outPreviews, res, depth);
                }
            }
        } catch (Exception ignored) {}
    }

    private static void resolveForwardRefs(ChatRefs chat, Result res) {
        if (chat.pendingResids.isEmpty() && chat.pendingPreviews.isEmpty()) return;
        Set<String> visited = new HashSet<String>();
        List<String> rQueue = new ArrayList<String>(chat.pendingResids);
        List<String> pQueue = new ArrayList<String>(chat.pendingPreviews);
        for (int depth = 0; depth < 6 && (!rQueue.isEmpty() || !pQueue.isEmpty()); depth++) {
            List<String> nextR = new ArrayList<String>();
            List<String> nextP = new ArrayList<String>();
            for (String r : rQueue) {
                if (!visited.add("r:" + r)) continue;
                FwdMedia fm = res.forwardByResid.get(r);
                if (fm != null) {
                    res.nestedResidResolved++;
                    chat.images.addAll(fm.images);
                    chat.videos.addAll(fm.videos);
                    nextR.addAll(fm.childResids);
                    nextP.addAll(fm.childPreviews);
                }
            }
            for (String p : pQueue) {
                if (!visited.add("p:" + p)) continue;
                FwdMedia fm = res.forwardByPreview.get(p);
                if (fm != null && fm != AMBIGUOUS_FWD) {
                    res.nestedPreviewResolved++;
                    chat.images.addAll(fm.images);
                    chat.videos.addAll(fm.videos);
                    nextR.addAll(fm.childResids);
                    nextP.addAll(fm.childPreviews);
                }
            }
            rQueue = nextR;
            pQueue = nextP;
        }
        chat.pendingResids.clear();
        chat.pendingPreviews.clear();
    }

    // ---------- main ----------
    static Result parse(File plainDir, String uin, String uid) throws Exception {
        Result res = new Result();
        JSONObject profile = new JSONObject();
        profile.put("uin", uin);
        profile.put("uid", uid);
        profile.put("nickname", "");
        res.profile = profile;

        SQLiteDatabase gi = openOptionalDb(new File(plainDir, "group_info.db"));
        SQLiteDatabase pi = openOptionalDb(new File(plainDir, "profile_info.db"));
        SQLiteDatabase nt = openReadOnlySafe(new File(plainDir, "nt_msg.db"));
        if (nt == null) throw new RuntimeException("无法打开解密后的 nt_msg.db");
        try {
            Map<String, String[]> profilesByUid = new HashMap<String, String[]>();
            Map<String, String[]> profilesByUin = new HashMap<String, String[]>();
            if (pi != null) {
                boolean hasRemarkCol = hasColumn(pi, "profile_info_v6", "20009");
                Cursor cp = null;
                try {
                    cp = pi.rawQuery("select \"1000\",\"1002\",\"20002\"" + (hasRemarkCol ? ",\"20009\"" : "") + " from profile_info_v6", null);
                    while (cp.moveToNext()) {
                        String puid = cp.isNull(0) ? "" : cp.getString(0);
                        String puin = cp.isNull(1) ? "" : cp.getString(1);
                        String pnick = cp.isNull(2) ? "" : cp.getString(2);
                        String premark = (hasRemarkCol && !cp.isNull(3)) ? cp.getString(3) : "";
                        String[] info = new String[]{puin, puid, pnick, premark};
                        if (!puid.isEmpty()) profilesByUid.put(puid, info);
                        if (!puin.isEmpty()) profilesByUin.put(puin, info);
                        if (uin.isEmpty() ? uid.equals(puid) : uin.equals(puin)) {
                            if (uin.isEmpty() && !puin.isEmpty() && !"0".equals(puin)) { uin = puin; profile.put("uin", puin); }
                            if (!pnick.isEmpty()) profile.put("nickname", pnick);
                        }
                    }
                } catch (Exception ignored) {
                } finally { if (cp != null) try { cp.close(); } catch (Exception ignored) {} }
            }

            Map<String, String> groupNames = new HashMap<String, String>();
            Map<String, Integer> groupMemberCounts = new HashMap<String, Integer>();
            if (gi != null) {
                Cursor cg = null;
                try {
                    cg = gi.rawQuery("select \"60001\",\"60007\" from group_list", null);
                    while (cg.moveToNext()) {
                        String gid = cg.getString(0);
                        if (gid != null) groupNames.put(gid, cg.getString(1) == null ? "" : cg.getString(1));
                    }
                } catch (Exception ignored) {
                } finally { if (cg != null) try { cg.close(); } catch (Exception ignored) {} }
                Cursor cm = null;
                try {
                    cm = gi.rawQuery("select \"60001\", count(*) from group_member3 group by \"60001\"", null);
                    while (cm.moveToNext()) {
                        String gid = cm.getString(0);
                        if (gid != null) groupMemberCounts.put(gid, cm.getInt(1));
                    }
                } catch (Exception ignored) {
                } finally { if (cm != null) try { cm.close(); } catch (Exception ignored) {} }
            }

            parseGroupTable(nt, "group_msg_table", "group", "", groupNames, groupMemberCounts, res);
            parseC2cTable(nt, "c2c_msg_table", "c2c_", "", uin, uid, profilesByUid, profilesByUin, res);
            parseC2cTable(nt, "c2c_temp_msg_table", "temp_", "临时会话 · ", uin, uid, profilesByUid, profilesByUin, res);
            parseGroupTable(nt, "discuss_msg_table", "group", "讨论组 ", groupNames, groupMemberCounts, res);
            parseDatalineTable(nt, res);

            for (ChatRefs c : res.chats) resolveForwardRefs(c, res);
            res.forwardByResid.clear();
            res.forwardByPreview.clear();
        } finally {
            if (gi != null) try { gi.close(); } catch (Exception ignored) {}
            if (pi != null) try { pi.close(); } catch (Exception ignored) {}
            try { nt.close(); } catch (Exception ignored) {}
        }
        return res;
    }

    // Keep DB open even if a single B-tree page is corrupt (DefaultDatabaseErrorHandler would delete & close the DB!)
    private static final DatabaseErrorHandler NOOP_ERR = dbObj -> {};

    private static SQLiteDatabase openReadOnlySafe(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY, NOOP_ERR);
            execPragma(db, "PRAGMA cache_size=-16384");
            execPragma(db, "PRAGMA mmap_size=268435456");
            return db;
        } catch (Exception e) { return null; }
    }

    private static void execPragma(SQLiteDatabase db, String sql) {
        Cursor c = null;
        try { c = db.rawQuery(sql, null); if (c != null) c.moveToFirst(); }
        catch (Exception ignored) {}
        finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
    }

    private static SQLiteDatabase openOptionalDb(File f) {
        return openReadOnlySafe(f);
    }

    private static long queryMaxRowId(SQLiteDatabase db, String table) {
        Cursor c = null;
        try {
            c = db.rawQuery("select max(rowid) from \"" + table + "\"", null);
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        return Long.MAX_VALUE;
    }

    private static void parseGroupTable(SQLiteDatabase nt, String table, String chatType, String namePrefix,
                                        Map<String, String> groupNames, Map<String, Integer> memberCounts,
                                        Result res) {
        if (!hasColumn(nt, table, "40800")) return;
        boolean has40021 = hasColumn(nt, table, "40021");
        boolean has40030 = hasColumn(nt, table, "40030");
        boolean has40900 = hasColumn(nt, table, "40900");
        String sql = "select rowid,"
                + (has40021 ? "\"40021\"" : "''") + ","
                + (has40030 ? "\"40030\"" : "''") + ","
                + "case when \"40800\" is not null and length(\"40800\") >= 28 and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                + (has40900 ? "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end" : "NULL")
                + " from \"" + table + "\" where rowid > ? order by rowid limit 6000";
        Map<String, ChatRefs> map = new LinkedHashMap<String, ChatRefs>();
        long lastRowId = 0;
        long maxRowId = queryMaxRowId(nt, table);
        int rows = 0, badChunks = 0;
        long badStep = 2000;
        try {
            while (lastRowId < maxRowId && badChunks < 80) {
                Cursor q = null;
                int batchCount = 0;
                try {
                    q = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                    while (q.moveToNext()) {
                        batchCount++;
                        rows++;
                        lastRowId = q.getLong(0);
                        try {
                            byte[] blob = q.isNull(3) ? null : q.getBlob(3);
                            if (blob == null || blob.length == 0) continue;
                            String gid = q.isNull(1) ? "" : q.getString(1);
                            if (gid.isEmpty() && !q.isNull(2)) gid = q.getString(2);
                            if (gid == null || gid.isEmpty()) continue;
                            String id = namePrefix.isEmpty() ? gid : ("discuss_" + gid);
                            ChatRefs cr = map.get(id);
                            if (cr == null) {
                                cr = new ChatRefs(id, chatType);
                                String gn = groupNames.containsKey(gid) ? groupNames.get(gid) : "";
                                cr.name = (gn == null || gn.isEmpty()) ? (namePrefix + gid) : gn;
                                cr.memberCount = memberCounts.containsKey(gid) ? memberCounts.get(gid) : 0;
                                map.put(id, cr);
                            }
                            byte[] fwd = q.isNull(4) ? null : q.getBlob(4);
                            scanMsgBody(blob, fwd, cr, res);
                        } catch (Exception ignoredRow) {}
                    }
                    badStep = 2000;
                    if ((rows % 60000) == 0 && rows > 0) {
                        CacheScanner.phase = "解析群聊消息 (" + (rows / 10000) + " 万行 · " + map.size() + " 群)";
                    }
                    if (batchCount < 6000) break;
                } catch (Exception e) {
                    badChunks++;
                    if (badChunks <= 3) {
                        CacheScanner.log("表 " + table + " rowid>" + lastRowId + " 遇到损坏页并跳过: " + e.getMessage());
                    }
                    if (maxRowId == Long.MAX_VALUE) break;
                    lastRowId += badStep;
                    long cap = Math.max(100000L, (maxRowId - lastRowId) / 16L);
                    badStep = Math.min(badStep * 2L, Math.max(2000L, cap));
                } finally {
                    if (q != null) try { q.close(); } catch (Exception ignored) {}
                }
            }
        } finally {
            for (ChatRefs cr : map.values()) {
                if (!cr.images.isEmpty() || !cr.videos.isEmpty() || !cr.pendingResids.isEmpty() || !cr.pendingPreviews.isEmpty()) {
                    res.chats.add(cr);
                }
            }
            if (rows > 0 || badChunks > 0) {
                CacheScanner.log("表 " + table + ": 已读 " + rows + " 行 -> " + map.size() + " 会话"
                        + (badChunks > 0 ? ("（跳过 " + badChunks + " 处损坏区间）") : ""));
            }
        }
    }

    private static void parseC2cTable(SQLiteDatabase nt, String table, String idPrefix, String namePrefix,
                                      String selfUin, String selfUid,
                                      Map<String, String[]> profilesByUid, Map<String, String[]> profilesByUin,
                                      Result res) {
        if (!hasColumn(nt, table, "40800")) return;
        boolean has40013 = hasColumn(nt, table, "40013");
        boolean has40020 = hasColumn(nt, table, "40020");
        boolean has40021 = hasColumn(nt, table, "40021");
        boolean has40030 = hasColumn(nt, table, "40030");
        boolean has40033 = hasColumn(nt, table, "40033");
        boolean has40090 = hasColumn(nt, table, "40090");
        boolean has40093 = hasColumn(nt, table, "40093");
        boolean has40900 = hasColumn(nt, table, "40900");
        String sql = "select rowid,"
                + (has40013 ? "\"40013\"" : "0") + ","
                + (has40020 ? "\"40020\"" : "''") + ","
                + (has40021 ? "\"40021\"" : "''") + ","
                + (has40030 ? "\"40030\"" : "''") + ","
                + (has40033 ? "\"40033\"" : "''") + ","
                + (has40090 ? "\"40090\"" : "''") + ","
                + (has40093 ? "\"40093\"" : "''") + ","
                + "case when \"40800\" is not null and length(\"40800\") >= 28 and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                + (has40900 ? "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end" : "NULL")
                + " from \"" + table + "\" where rowid > ? order by rowid limit 6000";
        Map<String, ChatRefs> map = new LinkedHashMap<String, ChatRefs>();
        long lastRowId = 0;
        long maxRowId = queryMaxRowId(nt, table);
        int rows = 0, badChunks = 0;
        long badStep = 2000;
        try {
            while (lastRowId < maxRowId && badChunks < 80) {
                Cursor q = null;
                int batchCount = 0;
                try {
                    q = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                    while (q.moveToNext()) {
                        batchCount++;
                        rows++;
                        lastRowId = q.getLong(0);
                        try {
                            byte[] blob = q.isNull(8) ? null : q.getBlob(8);
                            if (blob == null || blob.length == 0) continue;
                            long dir = q.isNull(1) ? 0 : q.getLong(1);
                            String sUid = q.isNull(2) ? "" : q.getString(2);
                            String peerUid = q.isNull(3) ? "" : q.getString(3);
                            String peerUin = q.isNull(4) ? "" : q.getString(4);
                            String sUin = q.isNull(5) ? "" : q.getString(5);
                            if ("0".equals(peerUin)) peerUin = "";
                            if ("0".equals(sUin)) sUin = "";
                            boolean isSelf = (!selfUin.isEmpty() && sUin.equals(selfUin)) || (!selfUid.isEmpty() && sUid.equals(selfUid)) || dir == 1 || dir == 2;
                            if (peerUin.isEmpty() && !peerUid.isEmpty()) {
                                String[] info = profilesByUid.get(peerUid);
                                if (info != null && info[0] != null && !info[0].isEmpty() && !"0".equals(info[0])) peerUin = info[0];
                            }
                            if (peerUin.isEmpty() && !isSelf && !sUin.isEmpty()) peerUin = sUin;
                            if (peerUid.isEmpty() && !isSelf && !sUid.isEmpty()) peerUid = sUid;
                            String key = !peerUin.isEmpty() ? peerUin : peerUid;
                            if (key.isEmpty()) continue;
                            String cid = idPrefix + key;
                            ChatRefs cr = map.get(cid);
                            if (cr == null) {
                                cr = new ChatRefs(cid, "c2c");
                                cr.peerUin = peerUin;
                                cr.memberCount = 2;
                                String[] info = !peerUin.isEmpty() ? profilesByUin.get(peerUin) : profilesByUid.get(peerUid);
                                if (info == null && !peerUid.isEmpty()) info = profilesByUid.get(peerUid);
                                if (info != null) {
                                    if (info[3] != null && !info[3].trim().isEmpty()) cr.name = info[3].trim();
                                    else if (info[2] != null && !info[2].trim().isEmpty()) cr.name = info[2].trim();
                                }
                                map.put(cid, cr);
                            }
                            if (cr.peerUin.isEmpty() && !peerUin.isEmpty()) cr.peerUin = peerUin;
                            if (cr.name.isEmpty() && !isSelf) {
                                String card = q.isNull(6) ? "" : q.getString(6);
                                String nick = q.isNull(7) ? "" : q.getString(7);
                                String cand = !card.trim().isEmpty() ? card.trim() : nick.trim();
                                if (!cand.isEmpty()) cr.name = cand;
                            }
                            byte[] fwd = q.isNull(9) ? null : q.getBlob(9);
                            scanMsgBody(blob, fwd, cr, res);
                        } catch (Exception ignoredRow) {}
                    }
                    badStep = 2000;
                    if ((rows % 60000) == 0 && rows > 0) {
                        CacheScanner.phase = "解析私聊消息 (" + (rows / 10000) + " 万行 · " + map.size() + " 人)";
                    }
                    if (batchCount < 6000) break;
                } catch (Exception e) {
                    badChunks++;
                    if (badChunks <= 3) {
                        CacheScanner.log("表 " + table + " rowid>" + lastRowId + " 遇到损坏页并跳过: " + e.getMessage());
                    }
                    if (maxRowId == Long.MAX_VALUE) break;
                    lastRowId += badStep;
                    long cap = Math.max(100000L, (maxRowId - lastRowId) / 16L);
                    badStep = Math.min(badStep * 2L, Math.max(2000L, cap));
                } finally {
                    if (q != null) try { q.close(); } catch (Exception ignored) {}
                }
            }
        } finally {
            for (ChatRefs cr : map.values()) {
                if (cr.images.isEmpty() && cr.videos.isEmpty() && cr.pendingResids.isEmpty() && cr.pendingPreviews.isEmpty()) continue;
                String base = !cr.name.isEmpty() ? cr.name : (!cr.peerUin.isEmpty() ? cr.peerUin : cr.id);
                cr.name = namePrefix.isEmpty() ? base : (namePrefix + base);
                res.chats.add(cr);
            }
            if (rows > 0 || badChunks > 0) {
                CacheScanner.log("表 " + table + ": 已读 " + rows + " 行 -> " + map.size() + " 会话"
                        + (badChunks > 0 ? ("（跳过 " + badChunks + " 处损坏区间）") : ""));
            }
        }
    }

    private static void parseDatalineTable(SQLiteDatabase nt, Result res) {
        String table = "dataline_msg_table";
        if (!hasColumn(nt, table, "40800")) return;
        boolean has40900 = hasColumn(nt, table, "40900");
        String sql = "select rowid, case when \"40800\" is not null and length(\"40800\") > 8 and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                + (has40900 ? "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end" : "NULL")
                + " from \"" + table + "\" where rowid > ? order by rowid limit 2000";
        ChatRefs cr = new ChatRefs("dataline", "c2c");
        cr.name = "我的电脑 / 设备传文件";
        long lastRowId = 0, maxRowId = queryMaxRowId(nt, table), badStep = 2000;
        int badChunks = 0;
        try {
            while (lastRowId < maxRowId && badChunks < 40) {
                Cursor q = null;
                int batchCount = 0;
                try {
                    q = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                    while (q.moveToNext()) {
                        batchCount++;
                        lastRowId = q.getLong(0);
                        try {
                            byte[] blob = q.isNull(1) ? null : q.getBlob(1);
                            if (blob == null || blob.length == 0) continue;
                            byte[] fwd = q.isNull(2) ? null : q.getBlob(2);
                            scanMsgBody(blob, fwd, cr, res);
                        } catch (Exception ignoredRow) {}
                    }
                    badStep = 2000;
                    if (batchCount < 2000) break;
                } catch (Exception e) {
                    badChunks++;
                    if (maxRowId == Long.MAX_VALUE) break;
                    lastRowId += badStep;
                    badStep = Math.min(badStep * 2L, 100000L);
                } finally {
                    if (q != null) try { q.close(); } catch (Exception ignored) {}
                }
            }
        } finally {
            if (!cr.images.isEmpty() || !cr.videos.isEmpty() || !cr.pendingResids.isEmpty() || !cr.pendingPreviews.isEmpty()) {
                res.chats.add(cr);
            }
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String col) {
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
            while (c.moveToNext()) {
                if (col.equals(c.getString(1))) return true;
            }
        } catch (Exception ignored) {
        } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        return false;
    }
}
