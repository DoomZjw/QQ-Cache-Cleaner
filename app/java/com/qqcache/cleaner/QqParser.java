package com.qqcache.cleaner;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Read-only parser for decrypted QQ NT databases (nt_msg.db, group_info.db, profile_info.db).
 * Synchronized with QQVault v1.2.2's nested-forward resolution and sticker/multi-table coverage.
 */
final class QqParser {
    static final class MediaMeta {
        String origName = "";
        int w = 0, h = 0;
        long duration = 0;
    }

    static final class Result {
        JSONObject profile;
        JSONArray fullGroups = new JSONArray();
        Map<String, JSONArray> forwardByResid = new HashMap<String, JSONArray>();
        Map<String, JSONArray> forwardByPreview = new HashMap<String, JSONArray>();
        Map<String, MediaMeta> mediaMeta = new HashMap<String, MediaMeta>();
        int nestedInlineResolved = 0;
        int nestedResidResolved = 0;
        int nestedPreviewResolved = 0;
    }

    private static final JSONArray AMBIGUOUS_ITEMS = new JSONArray();

    static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static void recordMeta(Result res, String md5, String name, int w, int h, long dur) {
        if (res == null || md5 == null || md5.isEmpty()) return;
        String k = md5.toLowerCase(Locale.US);
        MediaMeta mm = res.mediaMeta.get(k);
        if (mm == null) {
            mm = new MediaMeta();
            res.mediaMeta.put(k, mm);
        }
        if (mm.origName.isEmpty() && name != null && !name.trim().isEmpty()) mm.origName = name.trim();
        if (mm.w == 0 && w > 0) mm.w = w;
        if (mm.h == 0 && h > 0) mm.h = h;
        if (mm.duration == 0 && dur > 0) mm.duration = dur;
    }

    // ---------- content parsing ----------
    static JSONObject parseContent(List<ProtoReader.Field> sfs, Result res, byte[] forwardBlob) {
        return parseContent(sfs, res, forwardBlob, null, 0);
    }

    static JSONObject parseContent(List<ProtoReader.Field> sfs, Result res, byte[] forwardBlob,
                                   List<ProtoReader.Field> nested40900, int depth) {
        Map<Integer, List<ProtoReader.Field>> m = ProtoReader.byNum(sfs);
        long ct = ProtoReader.num(m, 45002, -1);
        JSONObject seg = new JSONObject();
        try {
            if (ct == 2) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                String name = ProtoReader.str(m, 45402, "");
                int w = (int) ProtoReader.num(m, 45411, 0);
                int h = (int) ProtoReader.num(m, 45412, 0);
                seg.put("k", "image");
                seg.put("md5", md5);
                if (!name.isEmpty()) seg.put("name", name);
                if (!md5.isEmpty()) recordMeta(res, md5, name, w, h, 0);
            } else if (ct == 5) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                String name = ProtoReader.str(m, 45402, "");
                int w = (int) ProtoReader.num(m, 45411, 0);
                int h = (int) ProtoReader.num(m, 45412, 0);
                long dur = ProtoReader.num(m, 45415, 0);
                seg.put("k", "video");
                seg.put("md5", md5);
                if (!name.isEmpty()) seg.put("name", name);
                if (!md5.isEmpty()) recordMeta(res, md5, name, w, h, dur);
            } else if (ct == 11) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                String name = ProtoReader.str(m, 45402, "");
                seg.put("k", "sticker");
                if (!md5.isEmpty()) {
                    seg.put("md5", md5);
                    recordMeta(res, md5, name, 0, 0, 0);
                }
            } else if (ct == 10 || ct == 16) {
                seg.put("k", "forward");
                if (ct == 10) {
                    String metaStr = ProtoReader.str(m, 47901, "");
                    JSONObject meta = new JSONObject();
                    try { meta = new JSONObject(metaStr); } catch (Exception ignored) {}
                    JSONObject detail = meta.optJSONObject("meta") instanceof JSONObject
                            ? meta.optJSONObject("meta").optJSONObject("detail") : null;
                    if (detail == null) detail = new JSONObject();
                    JSONArray news = new JSONArray();
                    JSONArray pv = detail.optJSONArray("news");
                    if (pv != null) for (int i = 0; i < pv.length(); i++) {
                        JSONObject n = pv.optJSONObject(i);
                        if (n != null && n.has("text")) news.put(n.optString("text"));
                    }
                    String resid = ProtoReader.str(m, 47904, "");
                    if (resid.isEmpty()) resid = detail.optString("resid", "");
                    if (resid.isEmpty()) resid = detail.optString("m_resid", "");
                    if (resid.isEmpty()) resid = detail.optString("uniseq", "");
                    if (resid.isEmpty()) resid = detail.optString("fileName", "");
                    seg.put("resid", resid);
                    String title = meta.optString("desc", "");
                    if (title.isEmpty()) title = meta.optString("prompt", "");
                    seg.put("title", title.isEmpty() ? "[聊天记录]" : title);
                    seg.put("preview", news);
                    seg.put("summary", detail.optString("summary", ""));
                    seg.put("items", new JSONArray());
                } else {
                    String xml = ProtoReader.str(m, 48602, "");
                    String brief = "";
                    java.util.regex.Matcher b = java.util.regex.Pattern.compile("brief=\"([^\"]*)\"").matcher(xml);
                    if (b.find()) brief = unescapeXml(b.group(1));
                    List<String> titles = new ArrayList<String>();
                    java.util.regex.Matcher t = java.util.regex.Pattern.compile("<title[^>]*>(.*?)</title>", java.util.regex.Pattern.DOTALL).matcher(xml);
                    while (t.find()) {
                        String tx = unescapeXml(t.group(1)).trim();
                        if (!tx.isEmpty()) titles.add(tx);
                    }
                    String title = titles.isEmpty() ? "" : titles.get(0);
                    JSONArray pv = new JSONArray();
                    for (int i = 1; i < titles.size(); i++) pv.put(titles.get(i));
                    if (pv.length() == 0 && !brief.isEmpty()) pv.put(brief);
                    String resid = ProtoReader.str(m, 48601, "");
                    if (resid.isEmpty()) {
                        java.util.regex.Matcher rm = java.util.regex.Pattern.compile("(?:m_resid|resid|m_fileName)=\"([^\"]+)\"").matcher(xml);
                        if (rm.find()) resid = rm.group(1);
                    }
                    seg.put("resid", resid);
                    seg.put("title", title.isEmpty() ? "[旧版合并转发]" : title);
                    seg.put("preview", pv);
                    seg.put("summary", brief);
                    seg.put("items", new JSONArray());
                }
                if (forwardBlob != null && forwardBlob.length > 0) {
                    JSONArray items = parse40900(forwardBlob, res, depth);
                    if (items.length() > 0) {
                        seg.put("items", items);
                        indexForwardSegment(seg, res);
                    }
                } else if (nested40900 != null && !nested40900.isEmpty()) {
                    JSONArray items = parse40900Fields(nested40900, res, depth);
                    if (items.length() > 0) {
                        seg.put("items", items);
                        res.nestedInlineResolved++;
                        indexForwardSegment(seg, res);
                    }
                }
            } else {
                return null; // Only media/forward segments matter for cache attribution
            }
        } catch (Exception ignored) {
            return null;
        }
        return seg;
    }

    private static String unescapeXml(String s) {
        return s.replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'");
    }

    static JSONArray parseMsgBody(byte[] blob, byte[] fwdBlob, Result res) {
        JSONArray segs = new JSONArray();
        if (blob == null || blob.length == 0) return segs;
        try {
            List<ProtoReader.Field> top = ProtoReader.parse(blob);
            for (ProtoReader.Field f : top) {
                if (f.num != 40800 || f.b == null) continue;
                JSONObject seg = parseContent(ProtoReader.parse(f.b), res, fwdBlob);
                if (seg != null) segs.put(seg);
            }
        } catch (Exception ignored) {}
        return segs;
    }

    static JSONArray parse40900(byte[] blob, Result res, int depth) {
        if (blob == null || blob.length == 0 || depth > 6) return new JSONArray();
        try {
            return parse40900Fields(ProtoReader.parse(blob), res, depth);
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    static JSONArray parse40900Fields(List<ProtoReader.Field> outer, Result res, int depth) {
        JSONArray items = new JSONArray();
        if (outer == null || outer.isEmpty() || depth > 6) return items;
        try {
            for (ProtoReader.Field f : outer) {
                if (f.num != 40900 || f.b == null) continue;
                List<ProtoReader.Field> cf = ProtoReader.parse(f.b);
                Map<Integer, List<ProtoReader.Field>> cd = ProtoReader.byNum(cf);
                List<ProtoReader.Field> child40900 = cd.get(40900);
                JSONArray segs = new JSONArray();
                for (ProtoReader.Field k : cf) {
                    if (k.num != 40800 || k.b == null) continue;
                    JSONObject seg = parseContent(ProtoReader.parse(k.b), res, null, child40900, depth + 1);
                    if (seg != null) segs.put(seg);
                }
                if (segs.length() > 0) {
                    JSONObject item = new JSONObject();
                    item.put("segments", segs);
                    items.put(item);
                }
            }
        } catch (Exception ignored) {}
        return items;
    }

    // ---------- local nested-forward index (resid + strict unique preview signature) ----------
    static String forwardPreviewKey(JSONObject seg) {
        if (seg == null) return null;
        JSONArray pv = seg.optJSONArray("preview");
        if (pv == null || pv.length() < 2) return null;
        StringBuilder norm = new StringBuilder();
        StringBuilder meaningful = new StringBuilder();
        for (int i = 0; i < pv.length() && i < 4; i++) {
            String line = pv.optString(i, "").trim();
            if (line.isEmpty()) continue;
            norm.append(line).append('\n');
            int colon = line.indexOf(':');
            if (colon < 0) colon = line.indexOf('：');
            String body = (colon >= 0 && colon < 24) ? line.substring(colon + 1) : line;
            body = body.replace("[图片]", "").replace("[视频]", "").replace("[聊天记录]", "").replace("[表情]", "").replace("[动画表情]", "").trim();
            meaningful.append(body);
        }
        if (meaningful.length() < 8) return null;
        String title = seg.optString("title", "").trim();
        String summary = seg.optString("summary", "").trim();
        return title + "|" + summary + "|" + norm.toString();
    }

    static void indexForwardSegment(JSONObject seg, Result res) {
        if (seg == null || res == null) return;
        JSONArray items = seg.optJSONArray("items");
        if (items == null || items.length() == 0) return;
        String resid = seg.optString("resid", "").trim();
        if (!resid.isEmpty() && !res.forwardByResid.containsKey(resid)) {
            res.forwardByResid.put(resid, items);
        }
        String pk = forwardPreviewKey(seg);
        if (pk != null) {
            JSONArray existing = res.forwardByPreview.get(pk);
            if (existing == null) {
                res.forwardByPreview.put(pk, items);
            } else if (existing != AMBIGUOUS_ITEMS) {
                if (existing.length() != items.length() || !existing.toString().equals(items.toString())) {
                    res.forwardByPreview.put(pk, AMBIGUOUS_ITEMS);
                }
            }
        }
    }

    /** Recursively resolve preview-only nested forward segments via global resid + unique preview fingerprint. */
    static void resolveNestedForwards(Result res) {
        if (res == null) return;
        for (int i = 0; i < res.fullGroups.length(); i++) {
            JSONObject g = res.fullGroups.optJSONObject(i);
            if (g == null) continue;
            JSONArray msgs = g.optJSONArray("messages");
            if (msgs == null) continue;
            for (int j = 0; j < msgs.length(); j++) {
                JSONObject m = msgs.optJSONObject(j);
                if (m != null) resolveSegs(m.optJSONArray("segments"), res, new HashSet<String>(), 0);
            }
        }
    }

    private static void resolveSegs(JSONArray segs, Result res, Set<String> visited, int depth) {
        if (segs == null || depth > 6) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i);
            if (s == null || !"forward".equals(s.optString("k"))) continue;
            String resid = s.optString("resid", "").trim();
            JSONArray items = s.optJSONArray("items");
            boolean empty = items == null || items.length() == 0;
            String addedKey = null;
            if (empty) {
                JSONArray matched = null;
                String by = null;
                if (!resid.isEmpty() && !visited.contains("r:" + resid)) {
                    matched = res.forwardByResid.get(resid);
                    if (matched != null && matched.length() > 0) { by = "resid"; addedKey = "r:" + resid; }
                }
                if (matched == null) {
                    String pk = forwardPreviewKey(s);
                    if (pk != null && !visited.contains("p:" + pk)) {
                        JSONArray cand = res.forwardByPreview.get(pk);
                        if (cand != null && cand != AMBIGUOUS_ITEMS && cand.length() > 0) {
                            matched = cand; by = "preview"; addedKey = "p:" + pk;
                        }
                    }
                }
                if (matched != null) {
                    try {
                        JSONArray copy = new JSONArray(matched.toString());
                        s.put("items", copy);
                        if ("resid".equals(by)) res.nestedResidResolved++;
                        else res.nestedPreviewResolved++;
                        items = copy;
                    } catch (Exception ignored) {}
                }
            } else if (!resid.isEmpty()) {
                addedKey = "r:" + resid;
            }
            if (items != null && items.length() > 0) {
                if (addedKey != null) visited.add(addedKey);
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) resolveSegs(it.optJSONArray("segments"), res, visited, depth + 1);
                }
                if (addedKey != null) visited.remove(addedKey);
            }
        }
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
        SQLiteDatabase nt = SQLiteDatabase.openDatabase(new File(plainDir, "nt_msg.db").getPath(), null, SQLiteDatabase.OPEN_READONLY);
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
                        if ((uin.isEmpty() ? uid.equals(puid) : uin.equals(puin))) {
                            if (uin.isEmpty() && !puin.isEmpty() && !"0".equals(puin)) { uin = puin; profile.put("uin", puin); }
                            if (!pnick.isEmpty()) profile.put("nickname", pnick);
                        }
                    }
                } catch (Exception ignored) {
                } finally { if (cp != null) try { cp.close(); } catch (Exception ignored) {} }
            }

            // group names & member counts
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

            // 1. Group messages
            parseGroupTable(nt, "group_msg_table", "group", "", groupNames, groupMemberCounts, res);
            // 2. Private chats (C2C)
            parseC2cTable(nt, "c2c_msg_table", "c2c_", "", uin, uid, profilesByUid, profilesByUin, res);
            // 3. Temp private chats (c2c_temp_msg_table)
            parseC2cTable(nt, "c2c_temp_msg_table", "temp_", "临时会话 · ", uin, uid, profilesByUid, profilesByUin, res);
            // 4. Discuss groups (discuss_msg_table)
            parseGroupTable(nt, "discuss_msg_table", "group", "讨论组 ", groupNames, groupMemberCounts, res);
            // 5. Dataline / My Computer (dataline_msg_table)
            parseDatalineTable(nt, res);

            // Resolve nested forwards across all parsed tables
            resolveNestedForwards(res);
        } finally {
            if (gi != null) try { gi.close(); } catch (Exception ignored) {}
            if (pi != null) try { pi.close(); } catch (Exception ignored) {}
            try { nt.close(); } catch (Exception ignored) {}
        }
        return res;
    }

    private static SQLiteDatabase openOptionalDb(File f) {
        if (f == null || !f.isFile()) return null;
        try { return SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY); }
        catch (Exception e) { return null; }
    }

    private static void parseGroupTable(SQLiteDatabase nt, String table, String chatType, String namePrefix,
                                        Map<String, String> groupNames, Map<String, Integer> memberCounts,
                                        Result res) {
        if (!hasColumn(nt, table, "40800")) return;
        boolean has40021 = hasColumn(nt, table, "40021");
        boolean has40030 = hasColumn(nt, table, "40030");
        boolean has40900 = hasColumn(nt, table, "40900");
        String sql = "select "
                + (has40021 ? "\"40021\"" : "''") + ","
                + (has40030 ? "\"40030\"" : "''") + ","
                + "\"40800\","
                + (has40900 ? "\"40900\"" : "NULL")
                + " from \"" + table + "\"";
        Cursor q = null;
        try {
            q = nt.rawQuery(sql, null);
            Map<String, JSONObject> groups = new LinkedHashMap<String, JSONObject>();
            while (q.moveToNext()) {
                String gid = q.isNull(0) ? "" : q.getString(0);
                if (gid.isEmpty() && !q.isNull(1)) gid = q.getString(1);
                if (gid == null || gid.isEmpty()) continue;
                byte[] blob = q.isNull(2) ? null : q.getBlob(2);
                byte[] fwd = q.isNull(3) ? null : q.getBlob(3);
                JSONArray segs = parseMsgBody(blob, fwd, res);
                if (segs.length() == 0) continue;
                String id = namePrefix.isEmpty() ? gid : ("discuss_" + gid);
                JSONObject g = groups.get(id);
                if (g == null) {
                    g = new JSONObject();
                    g.put("id", id);
                    g.put("chatType", chatType);
                    String gn = groupNames.containsKey(gid) ? groupNames.get(gid) : "";
                    if (gn == null) gn = "";
                    g.put("name", gn.isEmpty() ? (namePrefix + gid) : gn);
                    g.put("memberCount", memberCounts.containsKey(gid) ? memberCounts.get(gid) : 0);
                    g.put("messages", new JSONArray());
                    groups.put(id, g);
                }
                JSONObject msg = new JSONObject();
                msg.put("segments", segs);
                g.getJSONArray("messages").put(msg);
            }
            for (JSONObject g : groups.values()) res.fullGroups.put(g);
        } catch (Exception ignored) {
        } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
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
        String sql = "select "
                + (has40013 ? "\"40013\"" : "0") + ","
                + (has40020 ? "\"40020\"" : "''") + ","
                + (has40021 ? "\"40021\"" : "''") + ","
                + (has40030 ? "\"40030\"" : "''") + ","
                + (has40033 ? "\"40033\"" : "''") + ","
                + (has40090 ? "\"40090\"" : "''") + ","
                + (has40093 ? "\"40093\"" : "''") + ","
                + "\"40800\","
                + (has40900 ? "\"40900\"" : "NULL")
                + " from \"" + table + "\"";
        Cursor q = null;
        try {
            q = nt.rawQuery(sql, null);
            Map<String, JSONObject> chats = new LinkedHashMap<String, JSONObject>();
            Map<String, String[]> peerMeta = new HashMap<String, String[]>();
            while (q.moveToNext()) {
                byte[] blob = q.isNull(7) ? null : q.getBlob(7);
                byte[] fwd = q.isNull(8) ? null : q.getBlob(8);
                JSONArray segs = parseMsgBody(blob, fwd, res);
                if (segs.length() == 0) continue;

                long dir = q.isNull(0) ? 0 : q.getLong(0);
                String sUid = q.isNull(1) ? "" : q.getString(1);
                String peerUid = q.isNull(2) ? "" : q.getString(2);
                String peerUin = q.isNull(3) ? "" : q.getString(3);
                String sUin = q.isNull(4) ? "" : q.getString(4);
                if ("0".equals(peerUin)) peerUin = "";
                if ("0".equals(sUin)) sUin = "";
                boolean isSelf = (!sUin.isEmpty() && sUin.equals(selfUin)) || (!sUid.isEmpty() && sUid.equals(selfUid)) || dir == 1 || dir == 2;
                if (peerUin.isEmpty() && !peerUid.isEmpty()) {
                    String[] info = profilesByUid.get(peerUid);
                    if (info != null && info[0] != null && !info[0].isEmpty() && !"0".equals(info[0])) peerUin = info[0];
                }
                if (peerUin.isEmpty() && !isSelf && !sUin.isEmpty()) peerUin = sUin;
                if (peerUid.isEmpty() && !isSelf && !sUid.isEmpty()) peerUid = sUid;
                String key = !peerUin.isEmpty() ? peerUin : peerUid;
                if (key.isEmpty()) continue;
                String cid = idPrefix + key;
                String card = q.isNull(5) ? "" : q.getString(5);
                String nick = q.isNull(6) ? "" : q.getString(6);

                JSONObject chat = chats.get(cid);
                if (chat == null) {
                    chat = new JSONObject();
                    chat.put("id", cid);
                    chat.put("chatType", "c2c");
                    chat.put("peerUin", peerUin);
                    chat.put("memberCount", 2);
                    chat.put("messages", new JSONArray());
                    chats.put(cid, chat);
                    String[] info = !peerUin.isEmpty() ? profilesByUin.get(peerUin) : profilesByUid.get(peerUid);
                    if (info == null && !peerUid.isEmpty()) info = profilesByUid.get(peerUid);
                    String pname = "";
                    if (info != null) {
                        if (info[3] != null && !info[3].trim().isEmpty()) pname = info[3].trim();
                        else if (info[2] != null && !info[2].trim().isEmpty()) pname = info[2].trim();
                    }
                    peerMeta.put(cid, new String[]{peerUin, peerUid, pname});
                }
                String[] pm = peerMeta.get(cid);
                if (pm != null) {
                    if (pm[0].isEmpty() && !peerUin.isEmpty()) { pm[0] = peerUin; chat.put("peerUin", peerUin); }
                    if (pm[2].isEmpty() && !isSelf) {
                        String cand = !card.trim().isEmpty() ? card.trim() : nick.trim();
                        if (!cand.isEmpty()) pm[2] = cand;
                    }
                }
                JSONObject msg = new JSONObject();
                msg.put("segments", segs);
                chat.getJSONArray("messages").put(msg);
            }
            for (Map.Entry<String, JSONObject> en : chats.entrySet()) {
                String cid = en.getKey();
                JSONObject chat = en.getValue();
                String[] pm = peerMeta.get(cid);
                String pUin = pm == null ? "" : pm[0];
                String base = (pm != null && !pm[2].isEmpty()) ? pm[2] : (!pUin.isEmpty() ? pUin : cid);
                chat.put("name", namePrefix.isEmpty() ? base : (namePrefix + base));
                res.fullGroups.put(chat);
            }
        } catch (Exception ignored) {
        } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
    }

    private static void parseDatalineTable(SQLiteDatabase nt, Result res) {
        String table = "dataline_msg_table";
        if (!hasColumn(nt, table, "40800")) return;
        boolean has40900 = hasColumn(nt, table, "40900");
        Cursor q = null;
        try {
            q = nt.rawQuery("select \"40800\"," + (has40900 ? "\"40900\"" : "NULL") + " from \"" + table + "\"", null);
            JSONArray msgs = new JSONArray();
            while (q.moveToNext()) {
                byte[] blob = q.isNull(0) ? null : q.getBlob(0);
                byte[] fwd = q.isNull(1) ? null : q.getBlob(1);
                JSONArray segs = parseMsgBody(blob, fwd, res);
                if (segs.length() == 0) continue;
                JSONObject msg = new JSONObject();
                msg.put("segments", segs);
                msgs.put(msg);
            }
            if (msgs.length() > 0) {
                JSONObject chat = new JSONObject();
                chat.put("id", "dataline");
                chat.put("chatType", "c2c");
                chat.put("name", "我的电脑 / 设备传文件");
                chat.put("memberCount", 0);
                chat.put("messages", msgs);
                res.fullGroups.put(chat);
            }
        } catch (Exception ignored) {
        } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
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
