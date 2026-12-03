package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 「消息与调用日志」：记录每条过白名单的入站、主动发言、失败详情、耗时与 Token 消耗。
 *
 * 存进独立文件 files/inbox_logs.json（最多 150 条，保留完整原文以便点进详情查看）
 * 与 files/token_stats.json（按天与累计统计），不再把长文本塞进 agent_config.xml。
 * 首次加载自动迁移旧 prefs 里的 wechat_inbox。
 */
final class InboxStore {

    private static final String TAG = BridgeServer.TAG;
    static final String KEY = "wechat_inbox";
    private static final String LOGS_FILE = "inbox_logs.json";
    private static final String STATS_FILE = "token_stats.json";
    private static final int MAX_ENTRIES = 150;
    private static final int MAX_TEXT = 1500;
    private static final int MAX_REPLY = 2000;
    private static final int MAX_ERROR = 800;
    /** 刷盘节流窗口：1.5s 合并多次状态推进（record->meta->reply），减少写放大。 */
    private static final long FLUSH_DELAY_MS = 1500L;

    static final String STATE_REPLIED = "replied";
    static final String STATE_FAILED = "failed";
    static final String STATE_PREVIEW = "preview";
    static final String STATE_QUEUED = "queued";
    static final String STATE_SKIP = "skip";

    private static final List<JSONObject> BUFFER = new ArrayList<>();
    private static JSONObject stats = new JSONObject();
    private static Context appContext;
    private static long lastId = 0L;
    private static long lastFlush = 0L;
    private static boolean flushScheduled = false;
    private static boolean loaded = false;
    private static long journalLastId = 0L;
    private static final long JOURNAL_MAX = 512L * 1024L;
    private static final int JOURNAL_KEEP = 3;
    private static final java.util.concurrent.ScheduledExecutorService FLUSHER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "inbox-flush");
                t.setDaemon(true);
                return t;
            });

    private InboxStore() {}

    static synchronized void init(Context context) {
        if (appContext == null && context != null) {
            appContext = context.getApplicationContext();
        }
    }

    private static SharedPreferences prefs() {
        return appContext.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
    }


    private static void ensureLoaded() {
        if (loaded || appContext == null) return;
        boolean statsOk = false;
        // 1. 加载统计
        try {
            String rawStats = InboxFiles.readText(new File(appContext.getFilesDir(), STATS_FILE));
            if (rawStats != null && !rawStats.trim().isEmpty()) {
                stats = new JSONObject(rawStats);
            }
            statsOk = true;
        } catch (Exception ignored) {
            stats = new JSONObject();
        }
        rollDayIfNeeded();

        // 2. 加载日志（文件优先，不存在则迁移旧 prefs）；只有解析不崩才置 loaded，避免一次 I/O 异常永久失忆
        boolean logsOk = false;
        try {
            File f = new File(appContext.getFilesDir(), LOGS_FILE);
            String raw = f.isFile() ? InboxFiles.readText(f) : prefs().getString(KEY, "");
            if (raw != null && !raw.trim().isEmpty()) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length() && BUFFER.size() < MAX_ENTRIES; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    // 旧版失败是 state=skip 且 reason 以"生成失败："开头，迁移时归入 failed
                    if (STATE_SKIP.equals(o.optString("state"))
                            && o.optString("reason", "").startsWith("生成失败：")) {
                        o.put("state", STATE_FAILED);
                        o.put("errorDetail", o.optString("reason", ""));
                    }
                    BUFFER.add(o);
                }
            }
            logsOk = true;
        } catch (Exception ignored) {}
        if (statsOk && logsOk) loaded = true;
    }

    private static void rollDayIfNeeded() {
        String today = InboxFiles.todayKey();
        if (!today.equals(stats.optString("day", ""))) {
            try {
                stats.put("day", today)
                        .put("todayPrompt", 0)
                        .put("todayCompletion", 0)
                        .put("todayTotal", 0)
                        .put("todayOk", 0)
                        .put("todayFail", 0)
                        .put("todaySkip", 0)
                        .put("todayCalls", 0);
            } catch (Exception ignored) {}
        }
    }

    private static long nextId() {
        long now = System.currentTimeMillis();
        if (now <= lastId) now = lastId + 1;
        lastId = now;
        return now;
    }

    /** 兼容入口：记一条进来的白名单消息。 */
    static synchronized long record(String talker, String text) {
        return recordDetail(talker, "", "", text);
    }

    static synchronized long recordDetail(String talker, String sender, String trigger, String text) {
        ensureLoaded();
        long id = nextId();
        try {
            JSONObject o = new JSONObject()
                    .put("id", id)
                    .put("t", talker == null ? "" : talker)
                    .put("sender", sender == null ? "" : sender)
                    .put("trigger", trigger == null ? "" : trigger)
                    .put("ts", System.currentTimeMillis())
                    .put("text", InboxFiles.clip(text, MAX_TEXT))
                    .put("state", STATE_QUEUED)
                    .put("reason", "")
                    .put("errorDetail", "")
                    .put("reply", "")
                    .put("model", "")
                    .put("src", "")
                    .put("promptTokens", 0)
                    .put("completionTokens", 0)
                    .put("totalTokens", 0)
                    .put("durationMs", 0)
                    .put("tools", new JSONArray())
                    .put("sendStatus", "");
            BUFFER.add(0, o);
            while (BUFFER.size() > MAX_ENTRIES) BUFFER.remove(BUFFER.size() - 1);
            scheduleFlush();
        } catch (Exception ignored) {}
        return id;
    }

    /** 群分支解析完发送者与触发方式后补充元数据。 */
    static synchronized void updateMeta(long id, String sender, String trigger) {
        ensureLoaded();
        JSONObject o = find(id, null);
        if (o == null) return;
        try {
            if (sender != null && !sender.isEmpty()) o.put("sender", sender);
            if (trigger != null && !trigger.isEmpty()) o.put("trigger", trigger);
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 群消息剥掉「wxid:\n」前缀后回写正文，日志里就只剩人话。 */
    static synchronized void updateText(long id, String text) {
        ensureLoaded();
        JSONObject o = find(id, null);
        if (o == null) return;
        try {
            if (text != null && !text.isEmpty()) o.put("text", InboxFiles.clip(text, MAX_TEXT));
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 标记被规则跳过（没进模型）。 */
    static synchronized void markSkip(long id, String talker, String reason) {
        ensureLoaded();
        JSONObject o = find(id, talker);
        if (o == null) return;
        try {
            String prev = o.optString("state", "");
            o.put("state", STATE_SKIP);
            o.put("reason", reason == null ? "" : reason);
            if (!STATE_SKIP.equals(prev)) bumpCount("Skip", 1);
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 简版失败标记（无模型消耗）。 */
    static synchronized void markFailed(long id, String talker, String reason) {
        markFailed(id, talker, reason, "", "", "", 0L, null);
    }

    /** 完整失败记录（含异常详情、耗时、已消耗的 Token）。 */
    static synchronized void markFailed(long id, String talker, String reason, String errorDetail,
                                        String model, String src, long durationMs,
                                        ModelClient.ReplyResult usage) {
        ensureLoaded();
        JSONObject o = find(id, talker);
        if (usage != null) addUsageStats(usage);
        if (o == null) {
            scheduleFlush();
            return;
        }
        try {
            String prev = o.optString("state", "");
            o.put("state", STATE_FAILED);
            o.put("reason", reason == null ? "失败" : reason);
            o.put("errorDetail", InboxFiles.clip(errorDetail, MAX_ERROR));
            if (model != null && !model.isEmpty()) o.put("model", model);
            if (src != null && !src.isEmpty()) o.put("src", src);
            if (durationMs > 0) o.put("durationMs", durationMs);
            if (usage != null) applyUsage(o, usage);
            if (!STATE_FAILED.equals(prev)) {
                if (STATE_REPLIED.equals(prev)) bumpCount("Ok", -1);
                bumpCount("Fail", 1);
            }
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 兼容入口：标记已生成并发出回复。 */
    static synchronized void markReply(long id, String talker, String reply) {
        markReply(id, talker, reply, STATE_REPLIED, "已提交微信", "", "", 0L, null);
    }

    static synchronized void markReply(long id, String talker, String reply, String state,
                                       String sendStatus, String model, String src, long durationMs,
                                       ModelClient.ReplyResult usage) {
        ensureLoaded();
        if (usage != null) addUsageStats(usage);
        JSONObject o = find(id, talker);
        if (o == null) {
            scheduleFlush();
            return;
        }
        try {
            String prev = o.optString("state", "");
            String nextState = (state == null || state.isEmpty()) ? STATE_REPLIED : state;
            o.put("state", nextState);
            o.put("reply", InboxFiles.clip(reply, MAX_REPLY));
            o.put("reason", "");
            o.put("errorDetail", "");
            if (sendStatus != null) o.put("sendStatus", sendStatus);
            if (model != null && !model.isEmpty()) o.put("model", model);
            if (src != null && !src.isEmpty()) o.put("src", src);
            if (durationMs > 0) o.put("durationMs", durationMs);
            if (usage != null) applyUsage(o, usage);
            if ((STATE_REPLIED.equals(nextState) || STATE_PREVIEW.equals(nextState))
                    && !STATE_REPLIED.equals(prev) && !STATE_PREVIEW.equals(prev)) {
                bumpCount("Ok", 1);
            }
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 微信侧发送回执：若送达失败，把原本的 replied 改成 failed 并记录原因。 */
    static synchronized void markSendResult(long id, String talker, boolean queued, String detail) {
        ensureLoaded();
        JSONObject o = find(id, talker);
        if (o == null) return;
        try {
            if (queued) {
                o.put("sendStatus", (detail == null || detail.isEmpty()) ? "微信已接受" : detail);
            } else {
                String prev = o.optString("state", "");
                o.put("state", STATE_FAILED);
                o.put("reason", "微信发送失败");
                o.put("errorDetail", detail == null || detail.isEmpty() ? "微信发送队列拒绝或超时" : detail);
                o.put("sendStatus", "发送失败");
                if (STATE_REPLIED.equals(prev)) {
                    bumpCount("Ok", -1);
                    bumpCount("Fail", 1);
                } else if (!STATE_FAILED.equals(prev)) {
                    bumpCount("Fail", 1);
                }
            }
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 主动发言（ProactiveEngine）也记一条完整日志 + Token 消耗。 */
    static synchronized void recordProactive(String talker, String replyText, boolean ok,
                                             String reason, String errorDetail, String model,
                                             long durationMs, ModelClient.ReplyResult usage) {
        ensureLoaded();
        if (usage != null) addUsageStats(usage);
        long id = nextId();
        try {
            JSONObject o = new JSONObject()
                    .put("id", id)
                    .put("t", talker == null ? "" : talker)
                    .put("sender", "鲸鲸(主动)")
                    .put("trigger", "主动")
                    .put("ts", System.currentTimeMillis())
                    .put("text", "[主动发起对话]")
                    .put("state", ok ? STATE_REPLIED : STATE_FAILED)
                    .put("reason", ok ? "" : (reason == null ? "主动发言失败" : reason))
                    .put("errorDetail", ok ? "" : InboxFiles.clip(errorDetail, MAX_ERROR))
                    .put("reply", InboxFiles.clip(replyText, MAX_REPLY))
                    .put("model", model == null ? "" : model)
                    .put("src", "proactive")
                    .put("durationMs", Math.max(0L, durationMs))
                    .put("sendStatus", ok ? "已提交微信" : "未发送")
                    .put("promptTokens", 0)
                    .put("completionTokens", 0)
                    .put("totalTokens", 0)
                    .put("tools", new JSONArray());
            if (usage != null) applyUsage(o, usage);
            BUFFER.add(0, o);
            while (BUFFER.size() > MAX_ENTRIES) BUFFER.remove(BUFFER.size() - 1);
            bumpCount(ok ? "Ok" : "Fail", 1);
            scheduleFlush();
        } catch (Exception ignored) {}
    }

    /** 后台总结等不展示在对话列表里的调用，只累加 Token。 */
    static synchronized void recordExtraTokens(ModelClient.ReplyResult usage) {
        if (usage == null) return;
        ensureLoaded();
        addUsageStats(usage);
        scheduleFlush();
    }

    private static void applyUsage(JSONObject o, ModelClient.ReplyResult u) throws Exception {
        o.put("promptTokens", u.promptTokens);
        o.put("completionTokens", u.completionTokens);
        o.put("totalTokens", u.totalTokens);
        JSONArray tools = new JSONArray();
        for (String tn : u.toolsUsed) tools.put(tn);
        o.put("tools", tools);
    }

    private static void addUsageStats(ModelClient.ReplyResult u) {
        rollDayIfNeeded();
        try {
            stats.put("todayPrompt", stats.optLong("todayPrompt", 0) + u.promptTokens);
            stats.put("todayCompletion", stats.optLong("todayCompletion", 0) + u.completionTokens);
            stats.put("todayTotal", stats.optLong("todayTotal", 0) + u.totalTokens);
            stats.put("todayCalls", stats.optLong("todayCalls", 0) + Math.max(1, u.steps));

            stats.put("totalPrompt", stats.optLong("totalPrompt", 0) + u.promptTokens);
            stats.put("totalCompletion", stats.optLong("totalCompletion", 0) + u.completionTokens);
            stats.put("totalTotal", stats.optLong("totalTotal", 0) + u.totalTokens);
            stats.put("totalCalls", stats.optLong("totalCalls", 0) + Math.max(1, u.steps));
        } catch (Exception ignored) {}
    }

    private static void bumpCount(String suffix, int delta) {
        rollDayIfNeeded();
        try {
            long curT = Math.max(0, stats.optLong("today" + suffix, 0) + delta);
            long curA = Math.max(0, stats.optLong("total" + suffix, 0) + delta);
            stats.put("today" + suffix, curT);
            stats.put("total" + suffix, curA);
        } catch (Exception ignored) {}
    }

    private static JSONObject find(long id, String talker) {
        if (id > 0) {
            for (JSONObject o : BUFFER) {
                if (o.optLong("id", -1) == id) return o;
            }
        }
        if (talker != null) {
            for (JSONObject o : BUFFER) {
                if (talker.equals(o.optString("t", ""))) return o;
            }
        }
        return null;
    }

    static synchronized JSONArray snapshot() {
        ensureLoaded();
        JSONArray arr = new JSONArray();
        for (JSONObject o : BUFFER) arr.put(o);
        return arr;
    }

    static synchronized JSONObject statsJson() {
        ensureLoaded();
        rollDayIfNeeded();
        try {
            return new JSONObject(stats.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static synchronized int size() {
        ensureLoaded();
        return BUFFER.size();
    }

    static synchronized void clear() {
        BUFFER.clear();
        loaded = true;
        if (appContext != null) {
            prefs().edit().remove(KEY).apply();
            new File(appContext.getFilesDir(), LOGS_FILE).delete();
        }
    }

    static synchronized void clearAll() {
        clear();
        stats = new JSONObject();
        rollDayIfNeeded();
        if (appContext != null) {
            new File(appContext.getFilesDir(), STATS_FILE).delete();
        }
    }

    private static void scheduleFlush() {
        if (appContext == null || flushScheduled) return;
        flushScheduled = true;
        long wait = Math.max(0L, FLUSH_DELAY_MS - (System.currentTimeMillis() - lastFlush));
        try {
            FLUSHER.schedule(InboxStore::flush, wait, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            flushScheduled = false;
        }
    }

    /** 锁内只做字符串快照，所有磁盘 I/O（fsync + rename + journal）全部移出类锁，避免阻塞桥线程。 */
    private static void flush() {
        final File dir;
        final String logsJson;
        final String statsJson;
        final String journalLine;
        synchronized (InboxStore.class) {
            flushScheduled = false;
            lastFlush = System.currentTimeMillis();
            if (appContext == null) return;
            dir = appContext.getFilesDir();
            JSONArray arr = new JSONArray();
            for (JSONObject o : BUFFER) arr.put(o);
            logsJson = arr.toString();
            statsJson = stats.toString();
            if (!BUFFER.isEmpty()) {
                // 只记录已终态（replied/failed/skip/preview）的条目，queued 状态等终态后再追写一次完整行
                JSONObject head = BUFFER.get(0);
                long hid = head.optLong("id", 0L);
                String st = head.optString("state", "");
                if (hid > 0 && !STATE_QUEUED.equals(st) && hid != journalLastId) {
                    journalLastId = hid;
                    journalLine = head.toString() + "\n";
                } else {
                    journalLine = null;
                }
            } else {
                journalLine = null;
            }
        }
        try {
            InboxFiles.writeText(new File(dir, LOGS_FILE), logsJson);
            InboxFiles.writeText(new File(dir, STATS_FILE), statsJson);
            if (journalLine != null) InboxFiles.appendJournal(dir, journalLine);
        } catch (Exception e) {
            Log.w(TAG, "inbox_flush_fail " + e.getClass().getSimpleName());
        }
    }

}