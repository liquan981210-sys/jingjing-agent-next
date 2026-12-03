package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 群聊「环境上下文」缓冲：记住同一群里**没点名我**的最近几条发言，
 * 等真被 @ 或引用时，把这几条当作背景一起喂给模型。
 *
 * 为什么需要：以前群里没 @ 的消息直接 drop:group_prefix_miss 丢掉，
 * 模型只看见被点名那一句。群里 master 在讲「把 api 暴露给 Agent」、
 * Cora 在接话，被问「你可以吗」时它完全不知道前面聊了什么，只能瞎接。
 *
 * 边界（刻意保守）：
 *  - **只记白名单会话**（MessagePipeline 已校验过才会调用），不碰其他聊天
 *  - 只记**别人**说的话；自己的回复走 ConversationStore，不重复进这里
 *  - 每条截断 200 字，总共最多 max 条 / 1200 字，超过 10 分钟自动过期
 *  - 纯内存，不落盘、不进数据库，进程死即清空（不构成长期留存）
 *  - 只用于「理解背景」，提示词里明确要求不得逐条回应、不得当成自己说过
 */
final class AmbientContext {

    private static final String TAG = BridgeServer.TAG;

    /** 单条发言最多留多少字（群里的长贴只留开头就够理解语境）。 */
    private static final int MAX_ENTRY_CHARS = 200;
    /** 整体渲染上限，防止把 token 预算吃光。 */
    private static final int MAX_RENDER_CHARS = 1200;
    /** 过期时间：超过这么久的不再当"最近在聊"。 */
    private static final long TTL_MS = 10 * 60_000L;

    private static final class Line {
        final String sender;
        final String text;
        final long at;
        Line(String sender, String text, long at) {
            this.sender = sender;
            this.text = text;
            this.at = at;
        }
    }

    /** talker -> 环形缓冲 */
    private static final Map<String, List<Line>> BUFFERS = new LinkedHashMap<>();

    private AmbientContext() {}

    static boolean enabled(SharedPreferences prefs) {
        return prefs != null && prefs.getBoolean("wechat_ambient_on", true);
    }

    static int maxLines(SharedPreferences prefs) {
        if (prefs == null) return 8;
        int v = prefs.getInt("wechat_ambient_lines", 8);
        return v < 0 ? 0 : Math.min(v, 20);
    }

    /** 记一条「别人在群里说的话」。只应在白名单校验通过后调用。 */
    static void record(String talker, String sender, String text) {
        if (talker == null || text == null) return;
        String body = text.trim();
        if (body.contains("\u0001NOAT\u0001")) body = body.replace("\u0001NOAT\u0001", "").trim();
        if (body.isEmpty()) return;
        if (body.length() > MAX_ENTRY_CHARS) body = body.substring(0, MAX_ENTRY_CHARS) + "…";
        String who = (sender == null || sender.trim().isEmpty()) ? "某人" : sender.trim();
        if (who.length() > 40) who = who.substring(0, 40);
        synchronized (BUFFERS) {
            List<Line> list = BUFFERS.get(talker);
            if (list == null) {
                list = new ArrayList<>();
                BUFFERS.put(talker, list);
            }
            list.add(new Line(who, body, SystemClock.elapsedRealtime()));
            // 缓冲本身不设上限地长会吃掉内存，先砍到 40 条，渲染时再按配置取
            while (list.size() > 40) list.remove(0);
            if (BUFFERS.size() > 64) {
                Iterator<String> it = BUFFERS.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
            }
        }
    }

    /** 最近 windowMs 毫秒内，这个群有多少条别人发言（热聊判定用）。 */
    /** 最近窗口内是否有人抛了问题还没被接（主动开话题最值得挑的时机）。 */
    static boolean hasPendingQuestion(String talker, long windowMs) {
        if (talker == null) return false;
        long now = SystemClock.elapsedRealtime();
        java.util.List<Line> lines;
        synchronized (BUFFERS) {
            java.util.List<Line> src = BUFFERS.get(talker);
            if (src == null) return false;
            lines = new java.util.ArrayList<>(src);
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            Line l = lines.get(i);
            if (now - l.at > windowMs) break;
            String t = l.text == null ? "" : l.text;
            if (t.contains("？") || t.contains("?") || t.contains("怎么") || t.contains("为什么")
                    || t.contains("帮") || t.contains("吗")) return true;
        }
        return false;
    }

    static int countRecent(String talker, long windowMs) {
        if (talker == null) return 0;
        long cut = SystemClock.elapsedRealtime() - Math.max(0L, windowMs);
        synchronized (BUFFERS) {
            List<Line> list = BUFFERS.get(talker);
            if (list == null || list.isEmpty()) return 0;
            int n = 0;
            for (Line l : list) if (l.at >= cut) n++;
            return n;
        }
    }

    /**
     * 渲染成给模型看的背景块；没有内容时返回空串。
     * @param selfNames 我自己的昵称（含微信里显示的），命中的行标成「我」
     */
    static String render(String talker, SharedPreferences prefs, java.util.Set<String> selfNames) {
        if (talker == null || prefs == null) return "";
        int max = maxLines(prefs);
        if (max <= 0) return "";
        long now = SystemClock.elapsedRealtime();
        List<String> lines = new ArrayList<>();
        synchronized (BUFFERS) {
            List<Line> list = BUFFERS.get(talker);
            if (list == null || list.isEmpty()) return "";
            // 从后往前取 max 条未过期的；命中自己名字的行跳过或标明，不让模型把自己的话当别人说的
            for (int i = list.size() - 1; i >= 0 && lines.size() < max; i--) {
                Line l = list.get(i);
                if (now - l.at > TTL_MS) break;
                if (selfNames != null && selfNames.contains(l.sender)) continue;
                lines.add(0, l.sender + "：" + l.text);
            }
        }
        if (lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("[群友刚才在聊的背景（只供理解前因后果，绝对不要去回答这里面的问题，也不要逐条回应）]\n");
        int total = 0;
        for (String l : lines) {
            if (total + l.length() > MAX_RENDER_CHARS) break;
            sb.append("- ").append(l).append('\n');
            total += l.length();
        }
        sb.append("[/群友刚才在聊的背景]");
        return sb.toString();
    }

    /** 某个会话被清空/关规则时把缓冲一起丢掉。 */
    static void clear(String talker) {
        if (talker == null) return;
        synchronized (BUFFERS) { BUFFERS.remove(talker); }
    }

    static void clearAll() {
        synchronized (BUFFERS) { BUFFERS.clear(); }
    }

    /** 诊断用：当前缓冲了多少会话。 */
    static int size() {
        synchronized (BUFFERS) { return BUFFERS.size(); }
    }
}