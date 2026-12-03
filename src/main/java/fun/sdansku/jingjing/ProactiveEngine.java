package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 主动发起对话。
 *
 * 抄的是 AstrBot 的 proactive_chat 思路，但只保留三件真正有用的：
 *   1. **静默判定**：按「最后一次互动」算空闲时长，不是按固定 cron 点。
 *   2. **未回复计数**：连着两次主动都没人回就闭嘴，不做舔狗。
 *   3. **免打扰 + 每日上限**：复用现有 quiet hours 配置，绝不半夜发消息。
 *
 * 默认关闭（wechat_proactive_on=true，设置/开关可关闭）：装完不会自己给谁发消息，
 * 必须在控制中心手动打开，避免升级完就把客户群炸了。
 *
 * 所有时间戳存在 prefs 里，key 带 talker，进程重启不丢。
 */
final class ProactiveEngine {
    private static final String TAG = "JingjingBridge";

    static final int DEFAULT_AFTER_MIN = 90;
    static final int DEFAULT_DAILY = 2;
    static final int DEFAULT_CHANCE = 30;
    /** 全局两次主动之间的最小间隔，避免同时戳好几个人。 */
    private static final long GLOBAL_GAP_MS = 30 * 60_000L;
    /** 一条主动消息最多这么多字，防止模型写小作文。 */
    private static final int MAX_TEXT_CHARS = 300;

    interface Host {
        SharedPreferences prefs();
        boolean connected();
        /** 往指定会话发一条普通文本（不是命令回复）。 */
        boolean sendSay(String id, String talker, String text);
        void status(String value);
    }

    private final Context context;
    private final Host host;
    private long lastAttemptAt;

    ProactiveEngine(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
    }

    /** 收到对方消息：刷新空闲计时、清掉未回复计数。 */
    void noteInbound(String talker) {
        if (talker == null || talker.isEmpty()) return;
        try {
            host.prefs().edit()
                    .putLong("proactive_last_" + talker, System.currentTimeMillis())
                    .putInt("proactive_unans_" + talker, 0)
                    .apply();
        } catch (RuntimeException ignored) {
        }
    }

    /** 自己发出消息（含被动回复）：只刷新空闲计时，不动未回复计数。 */
    void noteOutbound(String talker) {
        if (talker == null || talker.isEmpty()) return;
        try {
            host.prefs().edit()
                    .putLong("proactive_last_" + talker, System.currentTimeMillis())
                    .apply();
        } catch (RuntimeException ignored) {
        }
    }

    /** 每分钟由 WechatService 调一次；所有条件不满足时安静返回。 */
    void tick() {
        SharedPreferences p;
        try {
            p = host.prefs();
        } catch (RuntimeException e) {
            return;
        }
        if (!p.getBoolean("wechat_proactive_on", true)) return;
        if (!p.getBoolean("wechat_enabled", false)) return;
        if (!host.connected()) return;

        long now = System.currentTimeMillis();
        if (lastAttemptAt > 0 && now - lastAttemptAt < GLOBAL_GAP_MS) return;
        if (inQuietHours(p)) return;

        ConfigVault.Snapshot cfg;
        try {
            cfg = new ConfigVault(context).snapshot();
        } catch (RuntimeException e) {
            return;
        }
        if (cfg == null || cfg.endpoint == null || cfg.endpoint.trim().isEmpty()
                || cfg.model == null || cfg.model.trim().isEmpty()
                || cfg.apiKey == null || cfg.apiKey.isEmpty()) {
            return;
        }

        int legacyAfter = clamp(p.getInt("wechat_proactive_after_min", DEFAULT_AFTER_MIN), 10, 1440);
        int minMin = clamp(p.getInt("wechat_proactive_min_min", legacyAfter), 10, 1440);
        int maxMin = clamp(p.getInt("wechat_proactive_max_min", Math.max(minMin, 240)), minMin, 1440);
        int daily = clamp(p.getInt("wechat_proactive_daily", DEFAULT_DAILY), 0, 10);
        int chance = clamp(p.getInt("wechat_proactive_chance", DEFAULT_CHANCE), 0, 100);
        int maxUnans = clamp(p.getInt("wechat_proactive_max_unans", 4), 0, 20);
        if (daily <= 0 || chance <= 0) return;

        long day = dayKey();
        String account = p.getString("wechat_account", "");
        for (String talker : targets(p, account)) {
            long last = p.getLong("proactive_last_" + talker, 0L);
            if (last <= 0) continue;
            int threshold = minMin == maxMin ? minMin
                    : minMin + ThreadLocalRandom.current().nextInt(maxMin - minMin + 1);
            if (now - last < threshold * 60_000L) continue;

            int used = p.getLong("proactive_day_" + talker, -1L) == day
                    ? p.getInt("proactive_count_" + talker, 0) : 0;
            if (used >= daily) continue;

            int unanswered = p.getInt("proactive_unans_" + talker, 0);
            if (maxUnans > 0 && unanswered >= maxUnans) continue;
            // 由 ReplyPolicy 决定"这次值不值得开口"，而不是单纯的到点掷骰子
            ReplyPolicy policy = ReplyPolicy.get(p);
            boolean pendingQ = AmbientContext.hasPendingQuestion(talker, 30 * 60_000L);
            int idleMin = (int) Math.max(0, Math.min(1440, (now - last) / 60_000L));
            if (!policy.allowProactive(talker, idleMin, pendingQ)) continue;

            lastAttemptAt = now;
            long pStart = System.currentTimeMillis();
            GenOutcome res = generate(cfg, account, talker, unanswered, p);
            if (res == null || res.text == null) {
                InboxStore.recordProactive(talker, "", false, "主动生成失败",
                        res == null ? "未知错误" : res.error,
                        cfg.model, System.currentTimeMillis() - pStart, res == null ? null : res.usage);
                continue;
            }
            String id = "proactive_" + now;
            // 生成期间配置可能已变（关总开关、撤白名单、会话改静音），提交前再查一次。
            if (!LiveSendGate.allowed(p, talker, host.connected())) {
                Log.i(TAG, "proactive_denied talker=" + talker + " unans=" + unanswered);
                InboxStore.recordProactive(talker, res.text, false, "主动发言被门禁拒绝",
                        "关总开关、撤销白名单或该会话已静音", cfg.model,
                        System.currentTimeMillis() - pStart, res.usage);
                continue;
            }
            boolean ok = host.sendSay(id, talker, res.text);
            Log.i(TAG, "proactive_send talker=" + talker + " ok=" + ok
                    + " unans=" + unanswered + " used=" + used);
            InboxStore.recordProactive(talker, res.text, ok,
                    ok ? "" : "微信发送队列拒绝", ok ? "" : "sendSay 返回 false",
                    cfg.model, System.currentTimeMillis() - pStart, res.usage);
            if (!ok) continue;
            rememberSent(account, talker, res.text);
            host.prefs().edit()
                    .putLong("proactive_last_" + talker, System.currentTimeMillis())
                    .putLong("proactive_day_" + talker, day)
                    .putInt("proactive_count_" + talker, used + 1)
                    .putInt("proactive_unans_" + talker, unanswered + 1)
                    .apply();
            host.status("主动发了一条消息");
            return;
        }
    }

    // ------------------------------------------------------------------ 生成

    private static final class GenOutcome {
        final String text;
        final String error;
        final ModelClient.ReplyResult usage;
        GenOutcome(String text, String error, ModelClient.ReplyResult usage) {
            this.text = text; this.error = error; this.usage = usage;
        }
    }

    private GenOutcome generate(ConfigVault.Snapshot cfg, String account, String talker,
                                int unanswered, SharedPreferences p) {
        MemoryStore memory = null;
        try {
            memory = new MemoryStore(context);
            String scope = ScopeKey.of(account, talker);
            List<String> recent = memory.recent(scope, 3);
            StringBuilder sb = new StringBuilder(512);
            String customPrompt = p.getString("wechat_proactive_prompt", "").trim();
            if (!customPrompt.isEmpty()) {
                sb.append(customPrompt
                        .replace("{{unanswered_count}}", String.valueOf(unanswered))
                        .replace("{{current_time}}", clockText()));
                sb.append('\n');
            } else {
                sb.append("[系统任务：主动发起一次对话]\n");
                sb.append("现在是 ").append(clockText()).append("。你已经有一段时间没和对方说话了，想主动打个招呼。\n");
                if (unanswered > 0) {
                    sb.append("你上次主动找他，他没有回复（已 ").append(unanswered)
                            .append(" 次）。语气里可以带一点点失落或困惑，但不要抱怨、不要追问为什么。\n");
                }
            }
            if (!recent.isEmpty()) {
                sb.append("最近的对话片段（从新到旧）：\n");
                for (String line : recent) {
                    sb.append("- ").append(oneLine(line, 160)).append('\n');
                }
            }
            sb.append("要求：只说一句话，20~60 字；符合你的人设；不复述上文；")
              .append("不问「在吗」；不解释你在做什么系统任务。");
            ModelClient.ReplyResult res = ModelClient.replyWithUsage(cfg.endpoint, cfg.apiKey, cfg.model,
                    cfg.persona, null, sb.toString());
            String clean = clean(res.text);
            if (clean.isEmpty()) return new GenOutcome(null, "模型返回空内容", res);
            Log.i(TAG, "proactive_gen talker=" + talker + " len=" + clean.length());
            return new GenOutcome(clean, "", res);
        } catch (Throwable t) {
            String err = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : (": " + t.getMessage()));
            Log.i(TAG, "proactive_gen fail " + err);
            return new GenOutcome(null, err, null);
        } finally {
            if (memory != null) {
                try {
                    memory.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void rememberSent(String account, String talker, String text) {
        MemoryStore memory = null;
        try {
            memory = new MemoryStore(context);
            String scope = ScopeKey.of(account, talker);
            memory.addMemo(scope, MemoryStore.KIND_TURN, "鲸鲸(主动): " + text);
        } catch (Throwable ignored) {
        } finally {
            if (memory != null) {
                try {
                    memory.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ 条件

    /** 复用 MessagePipeline 的免打扰小时区间（wechat_quiet_*）。 */
    private static boolean inQuietHours(SharedPreferences p) {
        if (!p.getBoolean("wechat_quiet_on", true)) return false;
        int qs = p.getInt("wechat_quiet_start", 1);
        int qe = p.getInt("wechat_quiet_end", 8);
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return (qs <= qe) ? (hour >= qs && hour < qe) : (hour >= qs || hour < qe);
    }

    /**
     * 候选会话：白名单里的**私聊**（群不主动），外加可选的 wechat_proactive_targets。
     * 白名单条目可能是 "account|talker"，只取 talker 段。
     */
    private static List<String> targets(SharedPreferences p, String account) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String raw = p.getString("wechat_allow", "");
        if (raw != null) {
            for (String entry : raw.split("[\\s,，]+")) {
                String e = entry == null ? "" : entry.trim();
                if (e.isEmpty()) continue;
                int bar = e.lastIndexOf('|');
                String talker = bar >= 0 ? e.substring(bar + 1) : e;
                if (account != null && !account.isEmpty() && bar >= 0) {
                    String owner = e.substring(0, bar);
                    if (!owner.isEmpty() && !owner.equals(account)) continue;
                }
                if (talker.isEmpty() || talker.endsWith("@chatroom")) continue;
                if (talker.startsWith("gh_")) continue;
                if (seen.add(talker)) out.add(talker);
            }
        }
        String extra = p.getString("wechat_proactive_targets", "");
        if (extra != null) {
            for (String entry : extra.split("[\\s,，]+")) {
                String t = entry == null ? "" : entry.trim();
                if (t.isEmpty() || t.endsWith("@chatroom")) continue;
                if (seen.add(t)) out.add(t);
            }
        }
        return out;
    }

    private static long dayKey() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR);
    }

    private static String clockText() {
        Calendar c = Calendar.getInstance();
        return String.format(java.util.Locale.ROOT, "%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    /** 去掉模型偶尔加上的引号、前缀和换行。 */
    private static String clean(String text) {
        if (text == null) return "";
        String s = text.trim();
        while (s.startsWith("\"") || s.startsWith("「") || s.startsWith("“")) {
            s = s.substring(1).trim();
        }
        while (s.endsWith("\"") || s.endsWith("」") || s.endsWith("”")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        int nl = s.indexOf('\n');
        if (nl > 0) s = s.substring(0, nl).trim();
        if (s.length() > MAX_TEXT_CHARS) s = s.substring(0, MAX_TEXT_CHARS);
        return s;
    }

    private static String oneLine(String text, int max) {
        if (text == null) return "";
        String s = text.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
