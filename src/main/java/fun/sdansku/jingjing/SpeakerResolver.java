package fun.sdansku.jingjing;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 群聊「谁在说话」的解析器。
 *
 * 起因：模型在群里认不清人——把别人发的当成主人发的，印象卡还写上了鲸鲸自己的名字。
 * 根因有两个：
 *   1. 送进模型的只有纯文本，从来没标注过说话人；
 *   2. AmbientContext 里存的是原始 wxid（wxid_example），模型看了一脸懵。
 *
 * 这里负责把 wxid 翻成昵称（通讯录缓存 → 微信成员表），并渲染成
 * 「昵称（wxid 尾号）：内容」这种模型能读懂的形式。
 */
final class SpeakerResolver {

    private SpeakerResolver() {}

    /** wxid → 昵称；查不到就不放进去。 */
    static Map<String, String> buildNameMap(Context ctx, String talker, String selfWxid) {
        Map<String, String> map = new HashMap<>();
        try {
            ContactStore.Snapshot cs = ContactStore.load(ctx);
            if (cs != null && cs.byUser != null) {
                for (Map.Entry<String, ContactStore.Entry> e : cs.byUser.entrySet()) {
                    String n = e.getValue().name;
                    if (n != null && !n.trim().isEmpty() && !n.equals(e.getKey())) {
                        map.put(e.getKey(), n.trim());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        if (selfWxid != null && !selfWxid.isEmpty()) {
            // 自己的 wxid 也登记一下，方便判断「这条是不是我说的」
            map.putIfAbsent(selfWxid, "");
        }
        return map;
    }

    /** 微信数据库查询回调（避免直接依赖 ReplyEngine.Host）。 */
    interface RoomQuery {
        JSONObject query(String kind, String talker, String keyword, int limit);
    }

    /** 从微信数据库补群成员昵称（只对群聊）。 */
    static void fillFromRoom(String talker, RoomQuery q, Map<String, String> map) {
        if (talker == null || !talker.endsWith("@chatroom") || q == null) return;
        try {
            JSONObject r = q.query("members", talker, "", 200);
            if (r == null || !r.optBoolean("ok", false)) return;
            JSONArray arr = r.optJSONArray("items");
            if (arr == null) arr = r.optJSONArray("members");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String u = o.optString("username", o.optString("u", "")).trim();
                String n = o.optString("name", o.optString("n", "")).trim();
                if (!u.isEmpty() && !n.isEmpty() && !n.equals(u)) map.put(u, n);
            }
        } catch (Exception ignored) {
        }
    }

    /** 昵称查不到时给个短代号，别让模型看一整串 wxid。 */
    static String display(String wxid, Map<String, String> map) {
        if (wxid == null) return "某人";
        String w = wxid.trim();
        if (w.isEmpty()) return "某人";
        String n = map.get(w);
        if (n != null && !n.isEmpty()) return n;
        if (w.startsWith("wxid_")) {
            String tail = w.substring(5);
            return tail.length() > 6 ? "群友" + tail.substring(tail.length() - 6) : "群友" + tail;
        }
        if (w.endsWith("@chatroom")) return "群聊";
        return w;
    }

    /**
     * 把一条群消息包成「谁说的」形式。
     * 已经是自己说的话不加前缀，避免模型把自己的话当别人说的。
     */
    static String annotate(String wxid, String text, Map<String, String> map,
                           Set<String> selfNames, String selfWxid) {
        String body = text == null ? "" : text.trim();
        if (body.isEmpty()) return "";
        boolean isSelf = selfWxid != null && selfWxid.equals(wxid);
        if (isSelf) return "（我自己）" + body;
        String who = display(wxid, map);
        if (selfNames != null && selfNames.contains(who)) return "（我自己）" + body;
        return who + "：" + body;
    }

    /** 把群背景缓冲渲染成带昵称的段落。 */
    static String renderAmbient(String raw, Map<String, String> map, Set<String> selfNames) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            // AmbientContext 输出形如「- wxid_xxx：内容」
            if (t.startsWith("- ")) {
                String rest = t.substring(2);
                int idx = rest.indexOf('：');
                if (idx < 0) idx = rest.indexOf(':');
                if (idx > 0) {
                    String who = rest.substring(0, idx).trim();
                    String body = rest.substring(idx + 1).trim();
                    String name = display(who, map);
                    if (selfNames != null && selfNames.contains(name)) continue;
                    sb.append("- ").append(name).append('：').append(body).append('\n');
                    continue;
                }
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    /** 给模型的一句自述：「你是 X，正在群 Y 里，刚才说话的是 Z」。 */
    static String sceneLine(String selfNick, String groupName, String speakerWxid,
                            Map<String, String> map, String selfWxid) {
        Set<String> parts = new LinkedHashSet<>();
        if (selfNick != null && !selfNick.isEmpty()) parts.add("你的微信昵称是「" + selfNick + "」");
        if (groupName != null && !groupName.isEmpty()) parts.add("当前群聊「" + groupName + "」");
        String sp = display(speakerWxid, map);
        boolean isSelf = selfWxid != null && selfWxid.equals(speakerWxid);
        parts.add(isSelf ? "刚才这句话是你自己发的" : "刚才这句话是「" + sp + "」说的");
        StringBuilder sb = new StringBuilder("[场景] ");
        int i = 0;
        for (String p : parts) {
            if (i++ > 0) sb.append("；");
            sb.append(p);
        }
        sb.append("。群里的每条消息都带「昵称：」前缀，看到自己的昵称就是你自己说的，不要当别人。");
        return sb.toString();
    }
}
