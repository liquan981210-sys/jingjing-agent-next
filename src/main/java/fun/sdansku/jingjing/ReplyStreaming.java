package fun.sdansku.jingjing;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** SSE仅用于观察首字与取消占位；正文等待完整结果，不将工具前言当最终回答外发。 */
final class ReplyStreaming {
    /** 当前任务，所有占位发送也经统一Host门禁。 */
    private final ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */;
    /** 当前模型是否已经收到增量或结束，用来取消定时占位。 */
    private volatile boolean modelDone /* 模型是否已有增量或完成 */;
    /** 定时任务句柄，模型结束时及时释放。 */
    private ScheduledFuture<?> placeholder;
    /** 完整发送流程是否失败，不允许最终落库为成功。 */
    boolean failed /* 任务或发送是否失败 */;
    /** 首字时间只用于排查延迟，不保存工具前言。 */
    private long firstDelta;
    /** 本轮模型请求开始时刻，用来算首字耗时。 */
    private long streamStarted;
    /** 同会话占位冷却时间，跨回复任务共享。 */
    private static final java.util.Map<String, Long> placeholderAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** 占位短句定时器，只执行短时间的发送入队。 */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(
            runnable /* 待执行占位任务 */ -> {
                Thread thread = new Thread(runnable, "jj-placeholder"); // 不阻止进程结束的计时线程
                thread.setDaemon(true);
                return thread;
            });
    /** 已有占位短语池，不另造工具声明。 */
    private static final String[] PHRASES = {"我看看喵", "等一下下～", "嗯，让我想想", "等我一下哦"};

    /** 将接收计时器绑定到当前回复任务。 */
    ReplyStreaming(ReplyTurn task /* 原始回复任务 */) { this.task = task; }
    /** 按原配置启用SSE读取，但绝不在delta回调中外发正文。 */
    boolean enabled() {
        return task.allowImgSend && !task.isVoiceTurn
                && task.before.getBoolean("wechat_stream_reply", true)
                && !task.before.getBoolean("wechat_events_on", false);
    }
    /** 在模型请求开始后安排原有慢请求占位。 */
    void start() {
        modelDone = false;
        firstDelta = 0;
        streamStarted = android.os.SystemClock.elapsedRealtime(); // 首字耗时的起点
        // 占位语开关与触发门槛都走配置：默认开启、6 秒
        boolean on = task.before.getBoolean("wechat_placeholder_on", true);
        int delayMs = task.before.getInt("wechat_placeholder_delay_ms", 6000); // 触发门槛（毫秒）
        if (delayMs < 500) delayMs = 500; // 下限 0.5s，避免每轮都抢跑
        if (delayMs > 60000) delayMs = 60000; // 上限 60s，避免永远不触发
        if (task.allowImgSend && on) {
            placeholder = TIMER.schedule(() -> {
                if (!modelDone && task.said.compareAndSet(false, true)) placeholder("slow_model");
            }, delayMs, TimeUnit.MILLISECONDS);
        }
    }
    /** 接到第一个SSE文本时停止占位；不缓存任何可能的工具前言。 */
    void delta(String delta /* 本次增量，只用于首字计时 */) {
        if (delta == null || delta.isEmpty()) return;
        modelDone = true;
        if (firstDelta == 0) firstDelta = android.os.SystemClock.elapsedRealtime();
    }
    /** 模型完成或抛错时都取消占位定时器。 */
    void stop() {
        modelDone = true;
        if (placeholder != null) placeholder.cancel(false);
        // 首字耗时只作为排查线索写日志，不参与任何发送判定。
        if (firstDelta > 0 && streamStarted > 0) {
            android.util.Log.i(BridgeServer.TAG,
                    "stream_first_delta ms=" + (firstDelta - streamStarted));
        }
    }
    /** 工具和慢模型共用占位冷却，但每次发送仍重新核验任务身份。 */
    boolean placeholder(String reason /* 工具或慢模型触发原因 */) {
        // 占位语总开关（配置，默认开）；关了就彻底不发
        if (!task.before.getBoolean("wechat_placeholder_on", true)) return false;
        // 群聊里只有被点名(@)才发占位；群里非点名的自动接话默认不发，除非显式允许群发
        boolean group = task.talker != null && task.talker.endsWith("@chatroom");
        boolean groupAllowed = task.before.getBoolean("wechat_placeholder_group", false);
        if (group && task.noAt && !groupAllowed) return false;
        long now = android.os.SystemClock.elapsedRealtime(); // 冷却使用单调时钟
        int coolSec = task.before.getInt("wechat_placeholder_cooldown_sec", 600); // 同会话冷却（秒）
        if (coolSec < 10) coolSec = 10;
        if (coolSec > 86400) coolSec = 86400;
        String key /* 当前作用域或配置键 */ = task.account + "|" + task.talker; // 冷却不能跨账号共用
        Long last = placeholderAt.get(key); // 当前会话上次占位时刻
        if (last != null && now - last < coolSec * 1000L) return false;
        // 过了冷却窗口还要过概率闸（配置，默认 40%），避免每轮都机械地来一句
        int chance = task.before.getInt("wechat_placeholder_chance", 40);
        if (chance < 0) chance = 0;
        if (chance > 100) chance = 100;
        if (java.util.concurrent.ThreadLocalRandom.current().nextInt(100) >= chance) return false;
        String[] pool = phrasePool(task.before); // 短语池：设置优先，空则内置 4 句
        String phrase = pool[java.util.concurrent.ThreadLocalRandom.current().nextInt(pool.length)]; // 随机一句
        boolean accepted /* 底层是否接受当前提交 */ = task.host.sendSay("say_" + task.id + "_placeholder", task.talker, phrase); // 即时门禁
        if (accepted) placeholderAt.put(key, now);
        android.util.Log.i(BridgeServer.TAG, "say_placeholder reason=" + reason + " ok=" + accepted);
        return accepted;
    }

    /** 占位短语池：优先用设置里的（换行 / | / 逗号分隔），为空或全部无效时回落内置 4 句。 */
    private static String[] phrasePool(android.content.SharedPreferences p /* 生成时配置快照 */) {
        String raw = p == null ? "" : p.getString("wechat_placeholder_phrases", "");
        if (raw != null && !raw.trim().isEmpty()) {
            java.util.List<String> list = new java.util.ArrayList<>();
            for (String s : raw.split("[\\n\\r|,，]+")) {
                String t = s.trim();
                if (t.isEmpty()) continue;
                if (t.length() > 40) t = t.substring(0, 40); // 单句最长 40 字
                list.add(t);
                if (list.size() >= 20) break; // 最多 20 句
            }
            if (!list.isEmpty()) return list.toArray(new String[0]);
        }
        return PHRASES; // 回落内置 4 句
    }
}
