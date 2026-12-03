package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 回复决策中枢：要不要回（私聊）、要不要接话（群里没 @）、要不要主动开话题。
 *
 * 参考了两家的做法，但只保留在手机上真正有用的部分：
 *   MaiBot 心流：查看概率不是常数——正聊着更容易接、冷场后收敛、
 *               连着说几次没人理就闭嘴（"最像而不是好"）。
 *   AstrBot 门禁：@ 必回、@ 后窗口、提问优先、冷却与每日上限。
 *
 * 输出三种意图 + 分数，分数会写进日志，方便按真实聊天回调参数。
 */
final class ReplyPolicy {
    private static final String TAG = BridgeServer.TAG;

    /** 决策结果。 */
    enum Decision { REPLY, JOIN, OBSERVE }

    private static final class State {
        double heat;              // 心流热度 0~2：近期活跃度 + 自己参与度
        long lastBotSpoke;        // 上次自己在这个会话说话（elapsedRealtime）
        long lastJoin;            // 上次主动接话
        int consecutive;          // 连续说了几次还没人接
        int ignored;              // 被无视的连续次数
    }

    private final SharedPreferences prefs;

    /**
     * 会话状态（热度 / 被无视 / 连续发言）必须在整个进程里共用一份。
     * 之前它是实例字段，ProactiveEngine 每轮 new 一个决策器，等于每次从零开算：
     * 主动打分只有 0.33 + idle 0.15 = 0.48，卡在阈值 0.50 下面，没有待答问题时永远发不出去。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, State> states =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static volatile ReplyPolicy shared;

    ReplyPolicy(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    /** 全进程共用同一个决策器，避免各处 {@code new ReplyPolicy(...)} 把状态打散。 */
    static synchronized ReplyPolicy get(SharedPreferences prefs) {
        ReplyPolicy p = shared;
        if (p == null || p.prefs != prefs) {
            p = new ReplyPolicy(prefs);
            shared = p;
        }
        return p;
    }

    // ---------------- 对外 ----------------

    /** 私聊 / 已通过群礼法的消息：要不要真的回。 */
    Decision decideReply(String talker, String sender, String text, long nowElapsed) {
        double p = replyProbability(talker);
        double score = p;
        StringBuilder reason = new StringBuilder("base=").append(fmt(p));
        score += heatBonus(talker, reason);
        score += questionBonus(text, reason);
        if (botSpokeRecently(talker, nowElapsed, 180_000L)) {
            score += d("flow_warm", 0.25, reason);
        }
        score -= ignoredPenalty(talker, reason);
        score -= quietPenalty(nowElapsed, talker, reason);
        double raw = score;
        score = clamp01(score);

        // 分数即概率：score 本来就是「这条消息值不值得回」的 0~1 打分，直接拿它当骰子。
        // 旧实现是 score >= 固定阈值(0.40) 就回，所以滑杆设 75 和设 50 都是每条必回，
        // 只有低到 40 以下才会静默——用户看到的「回复概率」形同虚设。
        // 改成掷骰后：50 就真的回一半，且提问/热聊/刚聊过仍会把 p 抬上去，保留心流。
        double roll = ThreadLocalRandom.current().nextDouble();
        Decision d = roll < score ? Decision.REPLY : Decision.OBSERVE;
        Log.i(TAG, "policy reply talker=" + safe(talker) + " raw=" + fmt(raw) + " p=" + fmt(score)
                + " roll=" + fmt(roll) + " -> " + d + " {" + reason + "}");
        return d;
    }

    /** 群里没 @、也不在 @ 窗口时：要不要主动接一句。 */
    Decision decideJoin(String talker, String sender, String text, long nowElapsed) {
        if (!prefs.getBoolean("wechat_group_auto_on", true)) return Decision.OBSERVE;
        if (!prefs.getBoolean("wechat_group_active_on", true)) return Decision.OBSERVE;
        int coolMin = clampInt(prefs.getInt("wechat_group_active_cool_min", 8), 1, 120);
        long last = state(talker).lastJoin;
        if (last > 0 && nowElapsed - last < coolMin * 60_000L) return Decision.OBSERVE;

        double base = clampInt(prefs.getInt("wechat_group_active_chance", 30), 0, 100) / 100.0;
        if (base <= 0) return Decision.OBSERVE;

        double score = base * 0.5;
        StringBuilder reason = new StringBuilder("base=").append(fmt(score));
        int recent = AmbientContext.countRecent(talker, 3 * 60_000L);
        int minMsgs = clampInt(prefs.getInt("wechat_group_active_min_msgs", 4), 1, 50);
        if (recent >= minMsgs) score += d("hot=" + recent, 0.20, reason);
        // 原来要求 2 倍热度（默认 8 条/3 分钟）才给 very_hot，实测群里 6 条也够热闹却永远拿不到，
        // 结果不 @ 时分数卡在 0.35~0.43，接话门槛 0.55 形同虚设。改成 1.5 倍（默认 6 条）。
        if (recent >= (minMsgs * 3 + 1) / 2) score += d("very_hot", 0.15, reason);
        score += heatBonus(talker, reason);
        score += questionBonus(text, reason);
        // 刚接过话、别人在回应 → 更容易续上；反之收敛
        if (botSpokeRecently(talker, nowElapsed, 120_000L)) score += d("flow_warm", 0.20, reason);
        score -= ignoredPenalty(talker, reason);
        score -= quietPenalty(nowElapsed, talker, reason);
        score = clamp01(score);

        double thr = threshold(talker, true);
        Decision d = score >= thr ? Decision.JOIN : Decision.OBSERVE;
        Log.i(TAG, "policy join talker=" + safe(talker) + " score=" + fmt(score)
                + " thr=" + fmt(thr) + " -> " + d + " {" + reason + "}");
        if (d == Decision.JOIN) state(talker).lastJoin = nowElapsed;
        return d;
    }

    /**
     * 主动开话题：给 ProactiveEngine 用的打分。
     *
     * 与"到点随机发一句"的区别：优先挑「刚有人提问没人接」和「热度还在」的会话，
     * 太久没动静（>12 小时）反而扣分——半夜两点硬聊两句只会让人拉黑。
     */
    boolean allowProactive(String talker, int idleMinutes, boolean pendingQuestion) {
        int chance = clampInt(prefs.getInt("wechat_proactive_chance", 20), 0, 100);
        if (chance <= 0) return false;
        double score = 0.25 + (chance / 100.0) * 0.4;
        StringBuilder why = new StringBuilder("base=").append(fmt(score));
        if (idleMinutes >= 30 && idleMinutes <= 360) score += d("idle_ok", 0.20, why);
        if (idleMinutes > 720) score -= d("too_long", 0.20, why);
        if (pendingQuestion) score += d("pending_q", 0.35, why);
        score += heatBonus(talker, why) * 0.5;
        score -= ignoredPenalty(talker, why);
        score -= quietPenalty(SystemClock.elapsedRealtime(), talker, why);
        boolean ok = clamp01(score) >= 0.50;
        Log.i(TAG, "policy proactive talker=" + safe(talker) + " idle=" + idleMinutes + "m"
                + " score=" + fmt(clamp01(score)) + " -> " + (ok ? "SEND" : "SKIP")
                + " {" + why + "}");
        return ok;
    }

    /** 自己刚发过言：记连续、更新热度与时间。 */
    void onBotSpoke(String talker, long nowElapsed) {
        State s = state(talker);
        s.lastBotSpoke = nowElapsed;
        s.consecutive++;
        s.heat = Math.min(2.0, s.heat + 0.35);
    }

    /** 自己发言后有人接了话：清掉"被无视"计数，热度回收一点（避免越聊越冲）。 */
    void onHumanAnswered(String talker, long nowElapsed) {
        State s = state(talker);
        if (s.consecutive > 0) {
            s.consecutive = 0;
            s.ignored = 0;
            s.heat = Math.min(2.0, s.heat + 0.15);
            Log.i(TAG, "policy answered talker=" + safe(talker) + " heat=" + fmt(s.heat));
        }
    }

    /** 心跳里调用：长时间没人回，累加"被无视"，并让热度衰减。 */
    void onTick(String talker, long nowElapsed) {
        State s = state(talker);
        if (s.lastBotSpoke > 0 && nowElapsed - s.lastBotSpoke > 180_000L && s.consecutive > 0) {
            s.consecutive = 0;
            s.ignored = Math.min(5, s.ignored + 1);
            s.heat = Math.max(0.0, s.heat - 0.5);
            Log.i(TAG, "policy ignored talker=" + safe(talker) + " streak=" + s.ignored
                    + " heat=" + fmt(s.heat));
        }
        // 冷场衰减：10 分钟没有自己参与，热度回落到基线
        if (s.lastBotSpoke == 0 || nowElapsed - s.lastBotSpoke > 600_000L) {
            s.heat = Math.max(0.0, s.heat - 0.05);
        }
    }

    // ---------------- 打分项 ----------------

    private double replyProbability(String talker) {
        double p = Double.NaN;
        try {
            String raw = prefs.getString("wechat_talk_value", null);
            if (raw != null && !raw.trim().isEmpty()) p = Double.parseDouble(raw.trim());
        } catch (Throwable ignored) {
        }
        if (Double.isNaN(p) || p < 0 || p > 1) {
            // 默认值必须和设置页滑杆显示的一致（MainActivity.java 的 75），
            // 否则「界面上是 75、实际按 85 算」，调参永远对不上。
            p = clampInt(prefs.getInt("wechat_reply_chance", 75), 0, 100) / 100.0;
        }
        return p;
    }

    /** 按会话热度加分：热度越高越容易接话，上限 +0.24。 */
    private double heatBonus(String talker, StringBuilder reason) {
        double h = Math.max(0.0, Math.min(2.0, state(talker).heat));
        double bonus = h * 0.12;   // 热度 2.0 → +0.24
        if (bonus >= 0.01) reason.append(" heat+").append(fmt(bonus));
        return bonus;
    }

    /** 提问/求助是最该回的信号；纯表情、单字则不额外加分。 */
    private double questionBonus(String text, StringBuilder reason) {
        if (text == null) return 0;
        String t = text.trim();
        if (t.length() < 2) return 0;
        double b = 0;
        if (t.contains("?") || t.contains("？")) b += d("q", 0.18, reason);
        String[] asks = {"吗", "怎么", "为什么", "为啥", "帮", "能不能", "可以", "如何", "什么", "哪"};
        for (String k : asks) {
            if (t.contains(k)) { b += d("ask:" + k, 0.08, reason); break; }
        }
        if (t.matches(".*[!！]{2,}.*")) b += d("excited", 0.05, reason);
        return Math.min(0.35, b);
    }

    /** 连续被无视要扣分，最多扣 0.45，避免一个人自说自话。 */
    private double ignoredPenalty(String talker, StringBuilder reason) {
        int streak = state(talker).ignored;
        if (streak <= 0) return 0;
        double p = Math.min(0.45, streak * 0.15);
        return d("ignored" + streak, -p, reason);
    }

    /** 夜间免打扰时段扣分；群内被点名是否放行由上层决定。 */
    private double quietPenalty(long nowElapsed, String talker, StringBuilder reason) {
        if (!prefs.getBoolean("wechat_quiet_on", true)) return 0;
        int qs = prefs.getInt("wechat_quiet_start", 1);
        int qe = prefs.getInt("wechat_quiet_end", 8);
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        boolean quiet = (qs <= qe) ? (hour >= qs && hour < qe) : (hour >= qs || hour < qe);
        if (!quiet) return 0;
        boolean group = talker != null && talker.endsWith("@chatroom");
        // 群里夜里被点名仍然可以回（由上层 @ 判定决定），这里只压主动接话
        if (group && !prefs.getBoolean("wechat_quiet_allow_mention", true)) return 0;
        return d("quiet", -0.35, reason);
    }

    /** 当前会话的接话门槛；连续发言三次后抬高，免得霸屏。 */
    private double threshold(String talker, boolean join) {
        double base = join
                ? clampInt(prefs.getInt("wechat_policy_join_threshold", 55), 0, 100) / 100.0
                : clampInt(prefs.getInt("wechat_policy_reply_threshold", 40), 0, 100) / 100.0;
        // 连续说过话还在继续：门槛抬高一点，免得一个人霸屏
        State s = state(talker);
        if (s.consecutive >= 3) base = Math.min(0.95, base + 0.1);
        return base;
    }

    /** 该会话是否在给定窗口内刚被我方说过话。 */
    private boolean botSpokeRecently(String talker, long nowElapsed, long windowMs) {
        long last = state(talker).lastBotSpoke;
        return last > 0 && nowElapsed - last < windowMs;
    }

    // ---------------- 小工具 ----------------

    private State state(String talker) {
        String key = safe(talker);
        State s = states.get(key);
        if (s == null) {
            s = new State();
            State prev = states.putIfAbsent(key, s);
            if (prev != null) s = prev;
        }
        // 白名单会话本来就不多；真涨到这个量说明混进了临时会话，整体清掉比泄漏内存划算
        if (states.size() > 200) states.clear();
        return s;
    }

    /** 把可能为空的会话键折成可打印文本。 */
    private static String safe(String v) {
        return v == null ? "" : v;
    }

    /** 记一项打分来源并原样返回它，便于链式相加。 */
    private static double d(String label, double delta, StringBuilder reason) {
        reason.append(' ').append(label).append(delta >= 0 ? "+" : "").append(fmt(delta));
        return delta;
    }

    /** 打分统一保留两位小数，日志里好看也好比对。 */
    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    /** 把打分夹在 0~1，分数就是掷骰概率。 */
    private static double clamp01(double v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    /** 把整数配置夹到合理区间，防手填越界。 */
    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
