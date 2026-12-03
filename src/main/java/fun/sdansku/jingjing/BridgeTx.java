package fun.sdansku.jingjing;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 桥的业务提交层：所有发往微信进程的帧在这里排队。
 *
 * 为什么单独一层：发送方法是「先入队、再由单线程顺序写出」的，入队到真正写出之间
 * 可能隔着几帧甚至几百毫秒。这期间如果微信重连、或同一连接换了登录账号，出队时再去取
 * 「当前连接」就会把旧任务写到新身份上 —— 换号后仍以新号发出旧会话的消息。
 *
 * 因此每个任务在入队前捕获 {@link Binding}（原连接 + 连接代次 + 原账号），出队时逐项核对，
 * 任何一项变化就丢弃该帧，绝不改写到当时的当前连接。
 */
final class BridgeTx {
    /** 日志标签，与桥保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    /** 所属桥，用于取当前连接、鉴权状态与断线清理。 */
    private final BridgeServer server;
    /** 所有出站帧串行写出，避免并发写撕裂 socket。 */
    private final ExecutorService tx = Executors.newSingleThreadExecutor();
    /** 文本帧的待回执表：写出后等微信 accept，超时记 send_no_ack。 */
    private final ConcurrentHashMap<String, Boolean> awaitingAck = new ConcurrentHashMap<>();
    /** 同步拍一拍/点名的等待表：id 到 future。 */
    private final ConcurrentHashMap<String, CompletableFuture<JSONObject>> pendingPat = new ConcurrentHashMap<>();
    /** 同步库查询的等待表：req 到 future。 */
    private final ConcurrentHashMap<String, CompletableFuture<JSONObject>> pendingDb = new ConcurrentHashMap<>();
    /** 超时计时器，用于回执超时与握手超时。 */
    private final Handler timer = new Handler(Looper.getMainLooper());
    /** 同步查询的请求号随机源。 */
    private final SecureRandom random = new SecureRandom();
    /**
     * 连接代次：新连接被接受、或同一连接重新 hello 时递增。
     * 排队中的任务只在自己捕获的代次仍然有效时才写出。
     */
    private volatile long epoch = 1L;
    /** 当前连接上报的登录账号，只用于绑定核对，不参与任何授权判断。 */
    private volatile String account = "";

    /** 绑定到所属桥。 */
    BridgeTx(BridgeServer server /* 所属桥实例 */) {
        this.server = server;
    }

    /**
     * 推进到新一代连接：旧代次排队中的业务帧全部作废。
     * @param account 新连接上报的登录账号，空串表示尚未上报
     */
    void nextEpoch(String account /* 新连接账号 */) {
        this.epoch = this.epoch + 1L;
        this.account = account == null ? "" : account;
    }

    /** 当前代次，供测试与诊断读取。 */
    long epoch() {
        return epoch;
    }

    /** 一次提交的固定目标：入队前捕获，出队时核对。 */
    private static final class Binding {
        /** 入队时的连接；出队时必须仍是同一个对象。 */
        final BridgeServer.Client client;
        /** 入队时的连接代次。 */
        final long epoch;
        /** 入队时的登录账号。 */
        final String account;

        /** 记录一份不可替换的提交目标。 */
        Binding(BridgeServer.Client client /* 原连接 */, long epoch /* 原代次 */, String account /* 原账号 */) {
            this.client = client;
            this.epoch = epoch;
            this.account = account;
        }
    }

    /** 捕获当前连接的一份绑定。 */
    private Binding capture() {
        synchronized (server.clientLock) {
            return new Binding(server.client, epoch, account);
        }
    }

    /**
     * 按绑定写出一帧。
     * 连接被换、代次推进，或账号变化时丢弃这一帧并记日志，绝不改写到新连接。
     * @param frame 已序列化的帧
     * @param binding 入队时捕获的目标
     * @return 是否真的写出
     */
    private boolean writeBound(String frame /* 待写帧 */, Binding binding /* 入队捕获目标 */) {
        BridgeServer.Client client = binding.client; // 原连接
        if (client == null || client.dead || !client.authed) {
            Log.i(TAG, "stale send dropped: connection gone");
            return false;
        }
        if (epoch != binding.epoch) {
            Log.w(TAG, "stale send dropped: epoch moved " + binding.epoch + "->" + epoch);
            return false;
        }
        if (!account.equals(binding.account)) {
            Log.w(TAG, "stale send dropped: account changed");
            return false;
        }
        if (!client.write(frame)) {
            Log.i(TAG, "send frame dropped: hook write failed");
            server.dropClient(client);
            return false;
        }
        return true;
    }

    /** 推送配置帧；配置属于连接级控制帧，不绑定业务账号。 */
    void pushCfg(boolean enabled /* 总开关 */, String allow /* 白名单原文 */, boolean img /* 收图开关 */,
                 boolean voice /* 收语音开关 */, boolean emoji /* 收表情开关 */, boolean pat /* 拍一拍开关 */,
                 boolean patBack /* 回拍开关 */, boolean keepAlive /* 保活开关 */, boolean quoteReply /* 引用开关 */,
                 int patBackChance /* 回拍概率 */, int replyDelayMin /* 延迟下限秒 */, int replyDelayMax /* 延迟上限秒 */) {
        tx.execute(() -> {
            BridgeServer.Client client = server.currentClient(); // 控制帧直接面向当前连接
            if (client == null || !client.authed) return;
            try {
                JSONObject cfg = new JSONObject();
                cfg.put("t", "cfg");
                cfg.put("enabled", enabled);
                cfg.put("allow", allow);
                cfg.put("img", img);
                cfg.put("voice", voice);
                cfg.put("emoji", emoji);
                cfg.put("pat", pat);
                cfg.put("patBack", patBack);
                cfg.put("autoSend", server.appContext().getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                        .getBoolean("wechat_auto_send", false));
                cfg.put("diag", server.appContext().getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                        .getBoolean("wechat_diag_log", false));
                cfg.put("keepAlive", keepAlive);
                cfg.put("quoteReply", quoteReply);
                cfg.put("patBackChance", patBackChance);
                cfg.put("replyDelayMin", replyDelayMin);
                cfg.put("replyDelayMax", replyDelayMax);
                if (!client.write(cfg.toString())) server.dropClient(client);
            } catch (Exception ignored) {
            }
        });
    }

    /** 一次性诊断：拉表情结构样本，只读。 */
    boolean requestEmojiProbe(String req /* 请求号 */) {
        return submit(binding -> {
            JSONObject frame = new JSONObject();
            frame.put("t", "emoji_probe");
            frame.put("req", req == null ? "" : req);
            return frame.toString();
        }, "emoji_probe");
    }

    /** 触发 @ 格式探针，只读。 */
    boolean requestAtProbe() {
        return submit(binding -> new JSONObject().put("t", "at_probe").toString(), "at_probe");
    }

    /** 拉取联系人清单，只读。 */
    boolean requestContacts() {
        return submit(binding -> new JSONObject().put("t", "get_contacts")
                .put("req", "c" + SystemClock.elapsedRealtime()).toString(), "get_contacts");
    }

    /** 拉取收藏表情清单，只读。 */
    boolean requestEmojiList() {
        return submit(binding -> new JSONObject().put("t", "get_emoji")
                .put("req", "e" + SystemClock.elapsedRealtime()).toString(), "get_emoji");
    }

    /** 取某个表情的原图字节，只读。 */
    boolean requestEmojiBlob(String req /* 请求号 */, String md5 /* 素材标识 */) {
        if (md5 == null || md5.trim().isEmpty()) return false;
        return submit(binding -> new JSONObject().put("t", "emoji_blob")
                .put("req", req == null ? "" : req).put("md5", md5).toString(), "emoji_blob");
    }

    /** 原生 @ 文本，结果走 sent ack。 */
    boolean sendAt(String id /* 消息键 */, String talker /* 会话 */, String user /* 被点名者 */, String text /* 正文 */) {
        if (id == null || talker == null || talker.isEmpty() || user == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_at").put("id", id).put("talker", talker)
                .put("user", user).put("text", text == null ? "" : text).toString(), "send_at");
    }

    /** 同步原生 @：写出后等 sent ack，最多等 timeoutMs。 */
    boolean sendAtSync(String id /* 消息键 */, String talker /* 会话 */, String user /* 被点名者 */,
                       String text /* 正文 */, long timeoutMs /* 等待上限 */) {
        if (talker == null || talker.isEmpty() || user == null || user.isEmpty()) return false;
        Binding binding = capture();
        if (binding.client == null || !binding.client.authed) return false;
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        pendingPat.put(id, future);
        try {
            JSONObject frame = new JSONObject();
            frame.put("t", "send_at").put("id", id).put("talker", talker).put("user", user)
                    .put("text", text == null ? "" : text);
            tx.execute(() -> writeBound(frame.toString(), binding));
            JSONObject reply = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return reply != null && reply.optBoolean("queued", false);
        } catch (Exception e) {
            pendingPat.remove(id);
            Log.i(TAG, "send_at_sync_timeout");
            return false;
        }
    }

    /** 同步拍一拍：写出后等 sent ack，最多等 timeoutMs。 */
    boolean sendPatSync(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */,
                        long timeoutMs /* 等待上限 */) {
        if (talker == null || talker.isEmpty()) return false;
        Binding binding = capture();
        if (binding.client == null || !binding.client.authed) return false;
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        pendingPat.put(id, future);
        try {
            JSONObject frame = new JSONObject();
            frame.put("t", "send_pat").put("id", id).put("talker", talker)
                    .put("user", user == null ? "" : user);
            tx.execute(() -> writeBound(frame.toString(), binding));
            JSONObject reply = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return reply != null && reply.optBoolean("queued", false);
        } catch (Exception e) {
            pendingPat.remove(id);
            Log.i(TAG, "send_pat_sync_timeout");
            return false;
        }
    }

    /** 请求撤回本会话我发的最后一条，结果走 revoke_result 异步回。 */
    boolean revokeLast(String id /* 消息键 */, String talker /* 会话 */) {
        if (talker == null || talker.isEmpty()) return false;
        return submit(binding -> new JSONObject().put("t", "revoke_last")
                .put("id", id == null ? "" : id).put("talker", talker).toString(), "revoke_last");
    }

    /** 只读库查询并同步等结果；桥不在、超时或回包出错都返回 null。 */
    JSONObject requestDbQuery(String kind /* 查询类型 */, String talker /* 目标会话 */,
                              String keyword /* 关键词 */, int limit /* 条数 */, long timeoutMs /* 等待上限 */) {
        Binding binding = capture();
        if (binding.client == null || !binding.client.authed) return null;
        final String req = "q" + System.currentTimeMillis() + "_"
                + Integer.toString(random.nextInt() & 0xffff, 16); // 本次查询请求号
        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        pendingDb.put(req, future);
        try {
            JSONObject frame = new JSONObject();
            frame.put("t", "db_query").put("req", req).put("kind", kind == null ? "" : kind)
                    .put("talker", talker == null ? "" : talker)
                    .put("keyword", keyword == null ? "" : keyword)
                    .put("limit", limit);
            tx.execute(() -> {
                if (!writeBound(frame.toString(), binding)) pendingDb.remove(req);
            });
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            pendingDb.remove(req);
            Log.i(TAG, "db_query_timeout kind=" + kind);
            return null;
        }
    }

    /** 发一张图片。 */
    boolean sendImage(String id /* 消息键 */, String talker /* 会话 */, String b64 /* 图片载荷 */,
                      boolean isRaw /* 原图标志 */) {
        if (id == null || talker == null || b64 == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_img").put("id", id).put("talker", talker)
                .put("b64", b64).put("raw", isRaw).toString(), "send_img");
    }

    /** 发一条语音。 */
    boolean sendVoice(String id /* 消息键 */, String talker /* 会话 */, String pcmB64 /* 音频载荷 */,
                      int sampleRate /* 采样率 */, int durationMs /* 时长毫秒 */) {
        if (id == null || talker == null || pcmB64 == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_voice").put("id", id).put("talker", talker)
                .put("pcm", pcmB64).put("rate", sampleRate).put("ms", durationMs).toString(), "send_voice");
    }

    /** 发一个文档文件（UTF-8 内容以 Base64 过桥）。 */
    boolean sendFile(String id /* 消息键 */, String talker /* 会话 */, String filename /* 文件名 */, String b64 /* Base64 内容 */) {
        if (id == null || talker == null || filename == null || b64 == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_file").put("id", id).put("talker", talker)
                .put("name", filename).put("b64", b64).toString(), "send_file");
    }

    /** 发一个表情。 */
    boolean sendEmoji(String id /* 消息键 */, String talker /* 会话 */, String md5 /* 素材标识 */) {
        if (id == null || talker == null || md5 == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_emoji").put("id", id).put("talker", talker)
                .put("md5", md5).toString(), "send_emoji");
    }

    /** 拍一拍。 */
    boolean sendPat(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */) {
        if (id == null || talker == null) return false;
        return submit(binding -> new JSONObject().put("t", "send_pat").put("id", id).put("talker", talker)
                .put("user", user == null ? "" : user).toString(), "send_pat");
    }

    /** 独立短句（占位句）；微信侧不回 ack，调用方不得据此认定正文已送达。 */
    boolean sendSay(String id /* 消息键 */, String talker /* 会话 */, String text /* 正文 */) {
        if (id == null || talker == null || text == null) return false;
        if (text.isEmpty() || text.length() > 200) return false;
        return submit(binding -> new JSONObject().put("t", "say").put("id", id).put("talker", talker)
                .put("text", text).toString(), "say");
    }

    /** 正文文本；写出后登记待回执。 */
    boolean sendReply(String id /* 消息键 */, String text /* 正文 */) {
        Binding binding = capture();
        if (binding.client == null || !binding.client.authed) return false;
        boolean written = false;
        try {
            JSONObject frame = new JSONObject();
            frame.put("t", "send");
            frame.put("id", id);
            frame.put("text", text);
            written = writeBound(frame.toString(), binding);
        } catch (Exception e) {
            written = false;
        }
        Log.i(TAG, "send_frame id=" + id + " len=" + (text == null ? 0 : text.length()));
        if (!written) return false;
        awaitingAck.put(id, Boolean.TRUE);
        timer.postDelayed(() -> {
            if (awaitingAck.remove(id) != null) Log.i(TAG, "send_no_ack id=" + id);
        }, 15_000L);
        return true;
    }

    /** 收到 sent 帧：先让同步等待者放行，再交回执处理。 */
    JSONObject takePendingPat(String id /* 回执标识 */) {
        CompletableFuture<JSONObject> future = id.isEmpty() ? null : pendingPat.remove(id);
        return future == null ? null : new JSONObject();
    }

    /** 取走一个同步拍一拍的等待者，没有则返回 null。 */
    CompletableFuture<JSONObject> pollPendingPat(String id /* 回执标识 */) {
        return id.isEmpty() ? null : pendingPat.remove(id);
    }

    /** 取走一个库查询的等待者。 */
    CompletableFuture<JSONObject> pollPendingDb(String req /* 请求号 */) {
        return req.isEmpty() ? null : pendingDb.remove(req);
    }

    /** 收到文本回执，清除超时表。 */
    void clearAwaitingAck(String id /* 回执标识 */) {
        awaitingAck.remove(id);
    }

    /** 当前连接断开：让所有在途等待立刻结束，并清空待回执表。 */
    void onConnectionLost() {
        for (CompletableFuture<JSONObject> future : pendingDb.values()) future.complete(null);
        pendingDb.clear();
        for (CompletableFuture<JSONObject> future : pendingPat.values()) future.complete(null);
        pendingPat.clear();
        awaitingAck.clear();
    }

    /** 停止提交线程；已入队但未写出的帧不再执行。 */
    void stop() {
        tx.shutdownNow();
    }

    /** 这一帧是否该发出去：桥在且已鉴权。 */
    private boolean ready() {
        return server.isAuthedConnected();
    }

    /** 业务帧的统一出口：先在当前连接上取绑定，再排队写出。 */
    private boolean submit(FrameBuilder builder /* 帧构造器 */, String label /* 日志标签 */) {
        if (!ready()) return false;
        Binding binding = capture();
        if (binding.client == null || !binding.client.authed) return false;
        tx.execute(() -> {
            try {
                if (!writeBound(builder.build(binding), binding)) {
                    Log.i(TAG, label + " dropped");
                }
            } catch (Exception e) {
                Log.w(TAG, label + " fail " + e.getClass().getSimpleName());
            }
        });
        return true;
    }

    /** 在提交线程里构造帧。 */
    private interface FrameBuilder {
        /** @return 已序列化的待写帧 */
        String build(Binding binding /* 入队捕获目标 */) throws Exception;
    }
}