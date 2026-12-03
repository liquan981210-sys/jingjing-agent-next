package fun.sdansku.jingjing;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 面向「猫猫日志」页面的内存日志环形缓冲。
 *
 * 设计：
 *  - 只保留最近 MAX 条，进程重启即清空（历史日志另外下发给文件也不做，太吵）
 *  - 每条自带递增序号，页面用 after=序号 做增量拉取，不重复也不丢行
 *  - 写内存的同时仍然写 logcat，方便 adb 现场排查
 *  - 文本统一用中文、面向阅读，不再输出 key=value 那种机器味
 */
final class ChatLog {

    static final int MAX = 1500;
    static final String INFO = "Info";
    static final String WARN = "Warn";
    static final String ERROR = "Error";

    /** 0=DEBUG 1=INFO 2=WARN 3=ERROR 4=OFF；默认 2（只把 WARN+ 送进 logcat，内存面板保留 INFO+）。 */
    static volatile int logcatLevel = 2;
    private static final int MAX_SNAPSHOT = 300;
    private static final long DEDUP_MS = 3000L;
    private static final Object LOCK = new Object();
    private static final ArrayDeque<Item> ITEMS = new ArrayDeque<>();
    private static final java.util.HashMap<String, Long> DEDUP = new java.util.HashMap<>();
    private static long seq = 0L;
    private static final SimpleDateFormat CLOCK =
            new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private static final SimpleDateFormat FULL =
            new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA);

    static final class Item {
        final long seq;
        final long ts;
        final String level;
        final String text;

        Item(long seq, long ts, String level, String text) {
            this.seq = seq;
            this.ts = ts;
            this.level = level;
            this.text = text;
        }
    }

    private ChatLog() {}

    static void add(String level, String text) {
        if (text == null) return;
        String lv = ERROR.equals(level) || WARN.equals(level) ? level : INFO;
        int want = ERROR.equals(lv) ? 3 : (WARN.equals(lv) ? 2 : 1);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Long last = DEDUP.get(text);
            if (last != null && now - last < DEDUP_MS) return;
            if (DEDUP.size() > 512) DEDUP.clear();
            DEDUP.put(text, now);
            seq++;
            ITEMS.addLast(new Item(seq, now, lv, text));
            while (ITEMS.size() > MAX) ITEMS.removeFirst();
        }
        // logcat I/O 放到类锁外面，避免 logd 拥塞时把桥线程和主线程全部卡住
        if (want >= logcatLevel) {
            if (want == 3) Log.e(BridgeServer.TAG, text);
            else if (want == 2) Log.w(BridgeServer.TAG, text);
            else Log.i(BridgeServer.TAG, text);
        }
    }

    static void info(String text) { add(INFO, text); }
    static void warn(String text) { add(WARN, text); }
    static void error(String text) { add(ERROR, text); }

    /** 群聊/私聊两个字，日志里天天要用。 */
    static String kind(String talker) {
        return talker != null && talker.endsWith("@chatroom") ? "群聊" : "私聊";
    }

    /** 收到一条消息。 */
    static void recv(String talker, String text, boolean image) {
        StringBuilder sb = new StringBuilder("接收 <- ").append(kind(talker))
                .append(" (").append(shortName(talker)).append(")");
        if (image) {
            sb.append(" [图片]");
        } else {
            String t = text == null ? "" : text.replace('\n', ' ');
            if (t.length() > 40) t = t.substring(0, 40) + "…";
            sb.append(" ").append(t.isEmpty() ? "[无文本]" : t);
        }
        info(sb.toString());
    }

    /** 一条消息被规则挡下。 */
    static void skip(String talker, String reason) {
        info("跳过 <- " + kind(talker) + " (" + shortName(talker) + ") 原因：" + reasonCn(reason));
    }

    /** 真正发出去了。 */
    static void sent(String talker, String text, boolean image) { sent(talker, text, image, -1L); }

    /** elapsedMs >= 0 时附上「微信 Nms 后接受」，让面板上的时间和真实送达对得上。 */
    static void sent(String talker, String text, boolean image, long elapsedMs) {
        StringBuilder sb = new StringBuilder("发送 -> ").append(kind(talker))
                .append(" (").append(shortName(talker)).append(")");
        if (image) {
            sb.append(" [图片]");
        } else {
            String t = text == null ? "" : text.replace('\n', ' ');
            if (t.length() > 60) t = t.substring(0, 60) + "…";
            sb.append(" ").append(t);
        }
        if (elapsedMs >= 0) sb.append("  (微信 ").append(elapsedMs).append("ms 后接受)");
        info(sb.toString());
    }

    /** wxid 太长，页面上一行放不下，掐头留尾便于认人。 */
    static String shortName(String talker) {
        if (talker == null) return "?";
        String t = talker.endsWith("@chatroom")
                ? talker.substring(0, talker.length() - "@chatroom".length()) : talker;
        if (t.length() <= 22) return t;
        return t.substring(0, 10) + "…" + t.substring(t.length() - 6);
    }

    /** 丢弃原因翻译成人话。 */
    static String reasonCn(String reason) {
        if (reason == null) return "未知";
        switch (reason) {
            case "chance_skip": return "本轮概率跳过";
            case "group_prefix_miss": return "群里没点名";
            case "group_at_other": return "群里 @ 了别人";
            case "group_at_empty": return "群里 @ 但无内容";
            case "dup": return "重复消息";
            case "cooldown": return "冷却中";
            case "quota": return "今日配额用完";
            case "quota_room": return "本群今日总配额用完";
            case "quiet_hours": return "夜间免打扰";
            case "chat_muted": return "该会话已静音";
            case "blocked_in": return "命中屏蔽词";
            case "not_allowed": return "不在白名单";
            case "disabled": return "总开关关闭";
            case "empty": return "空消息";
            case "self": return "自己发的";
            default: return reason;
        }
    }

    /** 增量快照：after 之后的最新条目（最多 MAX_SNAPSHOT 条），在锁外拼 JSON 与格式化时间。 */
    static JSONArray snapshot(long after, boolean info, boolean warn, boolean error) {
        java.util.ArrayList<Item> copy = new java.util.ArrayList<>(MAX_SNAPSHOT);
        synchronized (LOCK) {
            java.util.Iterator<Item> it = ITEMS.descendingIterator();
            while (it.hasNext() && copy.size() < MAX_SNAPSHOT) {
                Item x = it.next();
                if (x.seq <= after) break;
                copy.add(x);
            }
        }
        java.util.Collections.reverse(copy);
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        JSONArray arr = new JSONArray();
        for (Item it : copy) {
            boolean keep = (INFO.equals(it.level) && info)
                    || (WARN.equals(it.level) && warn)
                    || (ERROR.equals(it.level) && error);
            if (!keep) continue;
            try {
                arr.put(new JSONObject()
                        .put("seq", it.seq)
                        .put("t", fmt.format(new Date(it.ts)))
                        .put("lv", it.level)
                        .put("text", it.text));
            } catch (Exception ignored) {
                // JSONObject 不会在这里失败；防御式忽略
            }
        }
        return arr;
    }

    static long lastSeq() {
        synchronized (LOCK) { return seq; }
    }

    /** 导出用的纯文本全文（锁外拼字符串）。 */
    static String dump() {
        java.util.ArrayList<Item> copy;
        synchronized (LOCK) {
            copy = new java.util.ArrayList<>(ITEMS);
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA);
        StringBuilder sb = new StringBuilder();
        sb.append("猫猫日志（共 ").append(copy.size()).append(" 条）\n");
        for (Item it : copy) {
            sb.append('[').append(it.level).append("] ")
                    .append(fmt.format(new Date(it.ts))).append(' ')
                    .append(it.text).append('\n');
        }
        return sb.toString();
    }

    static void clear() {
        synchronized (LOCK) {
            ITEMS.clear();
            DEDUP.clear();
        }
    }
}
