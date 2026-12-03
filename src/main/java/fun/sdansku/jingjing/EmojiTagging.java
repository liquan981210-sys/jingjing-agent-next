package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 表情 AI 打标。
 *
 * 隐私边界（写死在这里，别在别处偷偷加料）：
 *  - 请求体只有：固定系统提示 + 固定指令 + **一张表情缩略图**
 *  - 不带聊天记录、不带联系人、不带会话 ID、不带历史、不带工具上下文
 *  - 未配置模型 / 未授权 AI → 直接失败，绝不假装打标成功
 *
 * 并发与状态：
 *  - 单线程顺序跑，避免把模型打爆；批量可暂停/恢复/取消
 *  - 进度写 prefs `emoji_tag_job`，界面（另一个组件）也能读
 *  - 写回走 EmojiLibrary.markTagged（带 manual=0），人工标签不会被覆盖
 */
final class EmojiTagging {

    private static final String TAG = BridgeServer.TAG;
    static final String KEY_JOB = "emoji_tag_job";

    /** 固定系统提示：只描述任务，不透露任何用户信息。 */
    private static final String PERSONA =
            "你是表情包标注器。只看给出的图片，输出严格 JSON，不要解释，不要 Markdown。";

    /** 固定指令：明确的输出契约。 */
    private static final String INSTRUCTION =
            "为这张聊天表情生成中文标签和一句描述。只输出 JSON 对象："
            + "{\"tags\":[\"标签1\",\"标签2\",\"标签3\"],\"desc\":\"不超过20字的描述\"}。"
            + "标签要求：2-4 个，每个 2-6 个汉字，描述情绪、动作或对象；不要包含人名、"
            + "品牌、账号、联系方式，不要复述图片里的文字内容。";

    interface Listener {
        void onProgress();
    }

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean cancel = new AtomicBoolean(false);
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private volatile String lastError = "";
    private volatile String state = "idle";
    private Thread worker;

    EmojiTagging(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
    }

    private String account() {
        return EmojiLibrary.normalizeAccount(prefs().getString("wechat_account", ""));
    }

    boolean isRunning() {
        return running.get();
    }

    /** 给界面看的任务快照。 */
    JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state);
            o.put("done", done.get());
            o.put("total", total.get());
            o.put("failed", failed.get());
            o.put("paused", paused.get());
            o.put("error", lastError);
        } catch (Exception ignored) {}
        return o;
    }

    private void publish(String newState) {
        state = newState;
        try {
            JSONObject o = status();
            o.put("updated", System.currentTimeMillis());
            prefs().edit().putString(KEY_JOB, o.toString()).apply();
        } catch (Exception ignored) {}
        if (listener != null) {
            try { listener.onProgress(); } catch (RuntimeException ignored) {}
        }
    }

    void start(boolean retryFailed) {
        if (running.get()) return;
        if (!prefs().getBoolean("wechat_emoji_ai_on", false)) {
            lastError = "未启用 AI 打标";
            publish("failed");
            return;
        }
        ConfigVault.Snapshot cfg;
        try {
            cfg = new ConfigVault(context).snapshot();
        } catch (RuntimeException e) {
            cfg = null;
        }
        if (cfg == null || cfg.endpoint == null || cfg.endpoint.trim().isEmpty()
                || cfg.model == null || cfg.model.trim().isEmpty()
                || cfg.apiKey == null || cfg.apiKey.isEmpty()) {
            lastError = "未配置模型";
            publish("failed");
            return;
        }
        final ConfigVault.Snapshot config = cfg;
        paused.set(false);
        cancel.set(false);
        done.set(0);
        failed.set(0);
        running.set(true);
        publish("running");
        final boolean includeFailed = retryFailed;
        worker = new Thread(() -> runBatch(config, includeFailed), "emoji-tagging");
        worker.setDaemon(true);
        worker.start();
    }

    void pause() {
        if (!running.get()) return;
        paused.set(true);
        publish("paused");
    }

    void resume() {
        if (!running.get()) return;
        paused.set(false);
        publish("running");
    }

    void stop() {
        cancel.set(true);
        paused.set(false);
        Thread t = worker;
        if (t != null) t.interrupt();
        publish("cancelled");
    }

    private void runBatch(ConfigVault.Snapshot config, boolean includeFailed) {
        EmojiLibrary lib = new EmojiLibrary(context, account());
        try {
            List<EmojiLibrary.Item> batch = lib.pendingBatch(50, includeFailed);
            total.set(batch.size());
            publish(batch.isEmpty() ? "completed" : "running");
            for (EmojiLibrary.Item item : batch) {
                if (cancel.get()) { publish("cancelled"); return; }
                while (paused.get() && !cancel.get()) {
                    try { Thread.sleep(300L); } catch (InterruptedException e) { break; }
                }
                if (cancel.get()) { publish("cancelled"); return; }
                boolean ok = tag(config, lib, item);
                if (ok) done.incrementAndGet(); else failed.incrementAndGet();
                publish(running.get() ? (paused.get() ? "paused" : "running") : "idle");
            }
            publish("completed");
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName();
            Log.w(TAG, "emoji_tag_batch_fail " + lastError);
            publish("failed");
        } finally {
            running.set(false);
            worker = null;
            lib.close();
        }
    }

    /** 单张打标（详情页重试）。 */
    boolean tagOne(String md5) {
        if (!EmojiLibrary.validMd5(md5)) return false;
        EmojiLibrary lib = new EmojiLibrary(context, account());
        try {
            EmojiLibrary.Item item = lib.get(md5);
            if (item == null || !item.imageReady()) {
                // 没有条目/没有可读缩略图：无法打标，直接放弃，别挂在 pending 无限重试
                lib.markFailed(md5, "没有可读缩略图，无法打标（已放弃）");
                return false;
            }
            ConfigVault.Snapshot cfg;
            try { cfg = new ConfigVault(context).snapshot(); } catch (RuntimeException e) { cfg = null; }
            if (cfg == null || cfg.apiKey == null || cfg.apiKey.isEmpty()
                    || cfg.model == null || cfg.model.trim().isEmpty()) {
                lib.markFailed(md5, "未配置视觉模型，无法打标（已放弃）");
                return false;
            }
            return tag(cfg, lib, item);
        } finally {
            lib.close();
        }
    }

    private boolean tag(ConfigVault.Snapshot config, EmojiLibrary lib, EmojiLibrary.Item item) {
        try {
            byte[] raw = EmojiFileStore.readFileBytes(item.thumb, 512 * 1024);
            if (raw == null) {
                lib.markFailed(item.md5, "缩略图不可读");
                return false;
            }
            String dataUrl = "data:image/png;base64,"
                    + android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
            // 注意：history=null、toolCtx=null —— 只带图 + 固定指令，别在此处加任何上下文
            String answer = ModelClient.reply(config.endpoint, config.apiKey, config.model,
                    PERSONA, null, INSTRUCTION, dataUrl, null);
            if (answer == null || answer.trim().isEmpty()) {
                lib.markFailed(item.md5, "模型返回为空");
                return false;
            }
            String tags = "";
            String desc = "";
            try {
                String json = extractJson(answer);
                JSONObject o = new JSONObject(json);
                JSONArray arr = o.optJSONArray("tags");
                StringBuilder sb = new StringBuilder();
                if (arr != null) {
                    for (int i = 0; i < arr.length() && sb.length() < 120; i++) {
                        String t = arr.optString(i, "").trim();
                        if (t.isEmpty() || t.length() > 12) continue;
                        if (sb.length() > 0) sb.append(',');
                        sb.append(t);
                    }
                }
                tags = sb.toString();
                desc = o.optString("desc", "").trim();
                if (desc.length() > 60) desc = desc.substring(0, 60);
            } catch (Exception e) {
                lib.markFailed(item.md5, "模型输出无法解析");
                return false;
            }
            if (tags.isEmpty() && desc.isEmpty()) {
                lib.markFailed(item.md5, "模型未给出标签");
                return false;
            }
            // 写回带 manual=0 条件：任务途中用户手工改过就不会被覆盖
            boolean written = lib.markTagged(item.md5, tags, desc);
            Log.i(TAG, "emoji_tag md5=" + item.md5 + " tags=" + tags.length()
                    + " desc=" + desc.length() + " written=" + written);
            return written;
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName();
            lib.markFailed(item.md5, msg);
            Log.w(TAG, "emoji_tag_fail md5=" + item.md5 + " " + msg);
            return false;
        }
    }

    /** 模型偶尔会包 ```json 或加说明，尽量把 JSON 抠出来。包级可见便于单测。 */
    static String extractJson(String raw) {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start >= 0 && end > start) return raw.substring(start, end + 1);
        return raw;
    }
}
