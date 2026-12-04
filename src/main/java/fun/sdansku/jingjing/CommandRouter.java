package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.Calendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;

/**
 * Phase-1 WeChat features kept out of the socket plumbing: deterministic slash
 * commands (answered without the model and without touching history) and the
 * per-chat cooldown / per-sender daily quota.
 */
final class CommandRouter {
    private static final String TAG = "JingjingBridge";
    static final String DEFAULT_TRIGGER = "/鲸鲸";
    static final int DEFAULT_COOLDOWN_SEC = 3;
    static final int DEFAULT_DAILY_QUOTA = 30;
    private static final String HELP = "可用指令：\n"
            + "/help 查看指令\n"
            + "/状态 运行状态（管理员）\n"
            + "/清记忆 清空当前会话记忆（管理员）\n"
            + "/导出记忆 导出全部记忆到文件（管理员）\n"
            + "/加知识 问|答 添加知识库（管理员）\n"
            + "/查知识 [词] 查知识库（管理员）\n"
            + "/删知识 ID 删知识库条目（管理员）\n"
            + "/开关 on|off 开启或关闭自动回复（管理员）\n"
            + "/日报 生成近期群聊日报";

    /** The little bit of the bridge service the router needs. */
    interface Host {
        SharedPreferences prefs();
        boolean connected();
        String appVersion();
        String modelName();
        int allowCount();
        boolean sendPlain(String id, String text);
        void clearHistory(String scope);
        String exportMemory();
        int kbCount(String scope);
        String kbAdd(String question, String answer, String scope);
        String kbSearch(String query, String scope);
        String kbDelete(long id, String scope);
        String dailyDigest(String talker);
        void pushCfg();
    }

    private static final class Window {
        long day;
        long last;
        int used;
    }

    private final Host host;
    private final Object lock = new Object();
    private final HashMap<String, Window> windows = new HashMap<>();
    /** 会话级日限额用的伪 sender 后缀（key() 里已经拼了一个 \u0000，这里双 \u0000 隔离）。 */
    private static final String ROOM_SUFFIX = "\u0000\u0000room";

    CommandRouter(Host host) {
        this.host = host;
    }

    // ---- group trigger ----------------------------------------------------

    /**
     * Strips the group addressing token. Returns the question text, or null when
     * the message is not addressed to 鲸鲸 (the caller logs group_prefix_miss).
     * Accepted: the configured trigger (default /鲸鲸), the built-in /鲸鲸, or a
     * leading "@name " mention. The remainder must not be empty.
     */
    static String groupBody(String body, String trigger) {
        return groupBody(body, trigger, null);
    }

    /**
     * Extracts the question when a group message addresses the bot via its
     * prefix trigger (/鲸鲸) or an @<selfName> mention (head or inline).
     * Mentions of OTHER users (@someoneElse) are ignored instead of replying.
     */
    private static final String[] ZERO_WIDTH = {"\u200b", "\u200c", "\u200d", "\u2060", "\ufeff"};

    /** 全角/零宽归一：＠→@，／→/，去掉不可见字符。 */
    static String normalizeAddressed(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\uFF20', '@').replace('\uFF0F', '/');
        for (String z : ZERO_WIDTH) s = s.replace(z, "");
        return s;
    }

    private static boolean isBoundary(char c) {
        return isSpace(c) || c == ',' || c == '，' || c == '。' || c == '.' || c == '!'
                || c == '！' || c == '?' || c == '？' || c == ':' || c == '：' || c == ';'
                || c == '；' || c == '、' || c == '…' || c == '~' || c == '～'
                || c == ')' || c == '）' || c == '"' || c == '\u201d' || c == '】';
    }

    /** 触发词/点名之后必须是边界，防止「/鲸鲸鱼」或「@鲸鲸大王」误触发。 */
    private static boolean boundaryAfter(String s, int pos) {
        if (s == null) return false;
        if (pos >= s.length()) return true;
        return isBoundary(s.charAt(pos));
    }

    /**
     * @ 之前不能是 ASCII 字母/数字（防把邮箱 a@鲸鲸.com 当成点名），
     * 允许行首、空白、标点以及中文直连（「请问@鲸鲸 今天天气」）。
     */
    private static boolean atBoundaryBefore(String s, int idx) {
        if (idx <= 0) return true;
        char c = s.charAt(idx - 1);
        return !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_');
    }

    /** 大小写无关子串查找，全部按原文索引返回，避免 toLowerCase 变长导致 substring 错位。 */
    private static int indexOfIgnoreCase(String text, String needle, int from) {
        int max = text.length() - needle.length();
        for (int i = Math.max(0, from); i <= max; i++) {
            if (text.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    /**
     * 严格版点名解析：触发词加边界；全角/零宽归一；单字昵称不参与文本点名；
     * Mentions of other users (@someoneElse) are ignored instead of replying.
     */
    static String groupBody(String body, String trigger, Set<String> selfNames) {
        String text = strip(normalizeAddressed(body));
        if (text.isEmpty()) return null;
        if (trigger != null) {
            String t = normalizeAddressed(trigger.trim());
            if (!t.isEmpty() && text.startsWith(t) && boundaryAfter(text, t.length())) {
                String rest = strip(text.substring(t.length()));
                if (!rest.isEmpty()) return rest;
            }
        }
        if (text.startsWith(DEFAULT_TRIGGER) && boundaryAfter(text, DEFAULT_TRIGGER.length())) {
            String rest = strip(text.substring(DEFAULT_TRIGGER.length()));
            if (!rest.isEmpty()) return rest;
        }
        if (selfNames != null && !selfNames.isEmpty()) {
            for (String rawName : selfNames) {
                String name = rawName == null ? "" : normalizeAddressed(rawName).trim();
                // 单字昵称误命概率太高，交给 msgsource.atuserlist 处理
                if (name.length() < 2) continue;
                String needle = "@" + name;
                int idx = indexOfIgnoreCase(text, needle, 0);
                while (idx >= 0) {
                    int end = idx + needle.length();
                    if (atBoundaryBefore(text, idx) && boundaryAfter(text, end)) {
                        String rest = strip(text.substring(0, idx) + " " + text.substring(end));
                        if (!rest.isEmpty()) return rest;
                    }
                    idx = indexOfIgnoreCase(text, needle, idx + 1);
                }
            }
        }
        return null;
    }

    /** atuserlist 已确认点了我时，把句首或边界处的「@某某 + \u2005」清掉（别误伤邮箱）。 */
    static String stripMentions(String raw) {
        String text = normalizeAddressed(raw);
        if (text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            boolean atStart = i == 0 || isSpace(text.charAt(i - 1)) || isBoundary(text.charAt(i - 1));
            if (c == '@' && atStart) {
                int j = i + 1;
                while (j < text.length() && !isSpace(text.charAt(j)) && !isBoundary(text.charAt(j))) j++;
                i = j;
                while (i < text.length() && isSpace(text.charAt(i))) i++;
                continue;
            }
            sb.append(c);
            i++;
        }
        return strip(sb.toString());
    }

    // ---- rate limits ------------------------------------------------------

    /**
     * Records an arrival and reports whether it may be handled. Returns null when
     * allowed, otherwise "cooldown" or "quota" for the drop log.
     */
    String admit(String talker, String sender, int cooldownSec, int quota) {
        String key = key(talker, sender);
        long now = SystemClock.elapsedRealtime();
        long day = localDay();
        synchronized (lock) {
            purge(day);
            Window w = windows.get(key);
            if (w == null || w.day != day) {
                w = new Window();
                w.day = day;
                windows.put(key, w);
            }
            if (cooldownSec > 0 && w.last > 0 && now - w.last < cooldownSec * 1000L) {
                return "cooldown";
            }
            if (quota > 0 && w.used >= quota) {
                return "quota";
            }
            // 再加一道会话级日上限（3 倍单人配额），防止群里靠改昵称刷上限
            Window room = windows.get(key(talker, ROOM_SUFFIX));
            if (room == null || room.day != day) {
                room = new Window();
                room.day = day;
                windows.put(key(talker, ROOM_SUFFIX), room);
            }
            if (quota > 0 && room.used >= quota * 3) {
                return "quota_room";
            }
            w.last = now;
            return null;
        }
    }

    /** Counts one reply against today's quota for this chat and sender. */
    void markReply(String talker, String sender) {
        String key = key(talker, sender);
        long day = localDay();
        synchronized (lock) {
            Window w = windows.get(key);
            if (w == null || w.day != day) {
                w = new Window();
                w.day = day;
                windows.put(key, w);
            }
            w.used++;
            Window room = windows.get(key(talker, ROOM_SUFFIX));
            if (room == null || room.day != day) {
                room = new Window();
                room.day = day;
                windows.put(key(talker, ROOM_SUFFIX), room);
            }
            room.used++;
        }
    }

    /** Replies already produced today, all chats and senders together. */
    int repliesToday() {
        long day = localDay();
        int total = 0;
        synchronized (lock) {
            for (java.util.Map.Entry<String, Window> e : windows.entrySet()) {
                if (e.getValue().day == day && !e.getKey().endsWith(ROOM_SUFFIX)) total += e.getValue().used;
            }
        }
        return total;
    }

    private void purge(long day) {
        if (windows.size() < 256) return;
        java.util.Iterator<Window> it = windows.values().iterator();
        while (it.hasNext()) if (it.next().day != day) it.remove();
    }

    private static String key(String talker, String sender) {
        return talker + '\u0000' + sender;
    }

    /** Local calendar day as YYYYMMDD; the counters reset when it changes. */
    private static long localDay() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.YEAR) * 10000L
                + (c.get(Calendar.MONTH) + 1) * 100L
                + c.get(Calendar.DAY_OF_MONTH);
    }

    // ---- commands ---------------------------------------------------------

    /** Lower-cased command name without the slash, or null when not a command. */
    static String command(String body) {
        if (body == null) return null;
        String text = strip(body);
        if (text.length() < 2) return null;
        char first = text.charAt(0);
        // A Chinese IME commonly emits the full-width slash; treat it as '/'.
        if (first != '/' && first != '\uFF0F') return null;
        int end = text.length();
        for (int i = 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == ' ' || ch == '\t' || ch == '\u3000') {
                end = i;
                break;
            }
        }
        return text.substring(1, end).toLowerCase(Locale.ROOT);
    }

    /** Trim that also drops the full-width and no-break spaces WeChat text carries. */
    static String strip(String body) {
        if (body == null) return null;
        int start = 0;
        int end = body.length();
        while (start < end && isSpace(body.charAt(start))) start++;
        while (end > start && isSpace(body.charAt(end - 1))) end--;
        return body.substring(start, end);
    }

    private static boolean isSpace(char ch) {
        return ch == '\u3000' || ch == '\u00a0' || ch == '\u2005' || Character.isWhitespace(ch);
    }

    /** Text after the command word, trimmed. */
    private static String argument(String body) {
        String text = strip(body);
        int i = 0;
        while (i < text.length() && !isSpace(text.charAt(i))) i++;
        return strip(text.substring(Math.min(i, text.length())));
    }

    /**
     * Handles a recognized command and replies as plain text. Returns false only
     * for an unknown command, so that the text can still go to the model.
     */
    boolean handle(String cmd, String body, String id, String talker, String account, String sender) {
        SharedPreferences p = host.prefs();
        if ("help".equals(cmd) || "帮助".equals(cmd)) {
            reply(id, HELP, talker, sender);
            return true;
        }
        if ("状态".equals(cmd) || "status".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            reply(id, status(p), talker, sender);
            return true;
        }
        if ("清记忆".equals(cmd) || "清空".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            host.clearHistory(ScopeKey.of(account, talker));
            reply(id, "已清空", talker, sender);
            return true;
        }
        if ("导出记忆".equals(cmd) || "export".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            reply(id, host.exportMemory(), talker, sender);
            return true;
        }
        if ("加知识".equals(cmd) || "kb_add".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            String arg = argument(body).replace('｜', '|');
            int bar = arg.indexOf('|');
            if (bar <= 0 || bar >= arg.length() - 1) {
                reply(id, "用法：/加知识 问题|答案", talker, sender);
                return true;
            }
            reply(id, host.kbAdd(arg.substring(0, bar), arg.substring(bar + 1), kbScope(account, talker)), talker, sender);
            return true;
        }
        if ("查知识".equals(cmd) || "kb".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            reply(id, host.kbSearch(argument(body), kbScope(account, talker)), talker, sender);
            return true;
        }
        if ("删知识".equals(cmd) || "kb_del".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            try {
                long kid = Long.parseLong(argument(body).trim());
                reply(id, host.kbDelete(kid, kbScope(account, talker)), talker, sender);
            } catch (NumberFormatException e) {
                reply(id, "用法：/删知识 条目ID", talker, sender);
            }
            return true;
        }
        if ("开关".equals(cmd) || "switch".equals(cmd)) {
            if (!admin(p, account, talker, sender)) return true;
            String arg = argument(body).toLowerCase(Locale.ROOT);
            if (arg.isEmpty()) {
                reply(id, "当前：" + (p.getBoolean("wechat_enabled", false) ? "已开启" : "已关闭"), talker, sender);
                return true;
            }
            boolean on;
            if ("on".equals(arg) || "开".equals(arg) || "开启".equals(arg)) on = true;
            else if ("off".equals(arg) || "关".equals(arg) || "关闭".equals(arg)) on = false;
            else {
                reply(id, "用法：/开关 on 或 /开关 off", talker, sender);
                return true;
            }
            p.edit().putBoolean("wechat_enabled", on).apply();
            // Reply first: the hook still has the old enabled flag until pushCfg.
            reply(id, on ? "已开启" : "已关闭", talker, sender);
            host.pushCfg();
            return true;
        }
        if ("日报".equals(cmd) || "digest".equals(cmd) || "daily".equals(cmd)) {
            reply(id, host.dailyDigest(talker), talker, sender);
            return true;
        }
        return false;
    }

    private String status(SharedPreferences p) {
        return "已连接：" + (host.connected() ? "是" : "否")
                + "\n版本：" + host.appVersion()
                + "\n模型：" + host.modelName()
                + "\n白名单：" + host.allowCount() + " 条"
                + "\n知识库：" + host.kbCount("") + " 条"
                + "\n冷却：" + clamp(p.getInt("wechat_cooldown_sec", DEFAULT_COOLDOWN_SEC), 0, 3600) + " 秒"
                + "\n每日配额：" + clamp(p.getInt("wechat_daily_quota", DEFAULT_DAILY_QUOTA), 0, 1000) + " 条"
                + "\n今日已回：" + repliesToday() + " 条";
    }

    /**
     * 所有管理命令共用真实账号与发送者授权，不保留空名单私聊特权。
     * @param p 当前配置，每次读取以使撤权即时生效
     * @param account 本轮来源账号，不能由机器人自身身份替代请求者
     * @param talker 本轮私聊联系人或群标识
     * @param sender 本轮真实请求者
     * @return 是否具备本账号下的管理权限
     */
    /** 指令作用到当前会话房间：知识库读写一律带这个 scope。 */
    private static String kbScope(String account, String talker) {
        return ScopeKey.check(ScopeKey.of(account, talker), talker);
    }

    private boolean admin(SharedPreferences p, String account, String talker, String sender) {
        // 授权结果只来自统一策略；白名单和群 ID 都不授予管理员身份。
        boolean authorized = p.getBoolean("wechat_connected", false)
                && account != null && account.equals(p.getString("wechat_account", ""))
                && AdminPolicy.isAdminSender(p.getString("wechat_admin", ""), account, sender, talker);
        if (!authorized) android.util.Log.i(TAG, "drop: not_admin");
        return authorized;
    }

    private void reply(String id, String text, String talker, String sender) {
        if (host.sendPlain(id, text)) markReply(talker, sender);
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }
}
