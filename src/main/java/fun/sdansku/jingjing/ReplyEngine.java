package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;


import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 串行安排回复任务并对外接收微信确认，不直接执行任务发送。 */
final class ReplyEngine {
    interface Host {
        /** 读取当前任务最新配置。 */
        SharedPreferences prefs();
        void status(String value /* 面板显示文本 */);
        void markReply(String talker /* 原始会话目标 */, String sender /* 真实发送者身份 */);
        boolean sendReply(String id /* 当前操作或消息关联标识 */, String text /* 待处理正文 */);
        boolean sendSay(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String text /* 待处理正文 */);
        boolean sendImage(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String b64 /* 图片Base64载荷 */, boolean isRaw /* 图片是否为原图 */);
        /** 发一个文档文件；false 表示桥接未受理。 */
        default boolean sendFile(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String filename /* 文件名 */, String b64 /* UTF-8 内容的 Base64 */) { return false; }
        boolean sendVoice(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String pcmB64 /* 编码后的音频载荷 */, int sampleRate /* 音频采样率 */, int durationMs /* 音频或请求耗时 */);
        boolean sendEmoji(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String md5 /* 微信表情素材标识 */);
        boolean sendPat(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String user /* 目标用户身份 */);
        /** 第 2 层：同步拍一拍，等服务器确认后才返回。 */
        default boolean sendPatSync(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String user /* 目标用户身份 */) { return sendPat(id, talker, user); }
        /** 第 2 层：原生 @user 发文本（同步等 ack）。 */
        default boolean sendAtSync(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String user /* 目标用户身份 */, String text /* 待处理正文 */) { return false; }
        /** 第 2 层：@ 发送结果给日志面板。 */
        default void onAtResult(String talker /* 原始会话目标 */, String user /* 目标用户身份 */, String text /* 待处理正文 */, boolean ok /* 当前操作提交结果 */) {}
        void onReplyFinished();
        /** 第 1 层：微信桥是否在线。 */
        default boolean bridgeConnected() { return false; }
        /** 发送回执：queued=true 表示微信已接受；elapsedMs 是从提交到接受的耗时。 */
        default void onSentResult(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, boolean queued /* 微信是否真实接受 */, long elapsedMs /* 提交至确认的耗时 */, String text /* 待处理正文 */) {}
        /** 第 2 层：请求撤回该会话里我发的最后一条；返回是否已提交给微信。 */
        default boolean revokeLast(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */) { return false; }
        /** 第 1 层：同步查微信本地库（kind = history | members）；查不到返回 null。 */
        default org.json.JSONObject dbQuery(String kind /* 微信数据库查询类型 */, String talker /* 原始会话目标 */, String keyword /* 查询关键词 */, int limit /* 最多返回条数 */) { return null; }
    }
    /** 应用环境，供任务和会话存储使用。 */
    final Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 原始宿主，只能交给任务门禁包装器，不能直接执行任务副作用。 */
    final Host rawHost;
    /** 串行生成队列，避免同一模型请求争抢。 */
    final ThreadPoolExecutor jobs = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(8));
    /** 回执账本，汇合完整文本和微信确认。 */
    final ReplyAcknowledgements acknowledgements;
    /** 创建回复队列及回执账本。 */
    ReplyEngine(Context context /* 应用环境，用于本地存储与素材读取 */, Host host /* 带身份门禁的宿主接口 */) {
        this.context = context.getApplicationContext();
        this.rawHost = host;
        this.acknowledgements = new ReplyAcknowledgements(this.context, host);
    }
    /** 停止新任务并中断待执行回复。 */
    void shutdown() { jobs.shutdownNow(); acknowledgements.shutdown(); }
    /** 查询回执所属会话，不推断当前任务身份。 */
    String talkerOf(String ackId /* 微信确认关联标识 */) { return acknowledgements.talkerOf(ackId); }
    /** 接收微信确认；完整文本就绪后只落库一次。 */
    void recordSentAck(String ackId /* 微信确认关联标识 */, boolean queued /* 微信是否真实接受 */) { acknowledgements.ack(ackId, queued); }
    /** 入队一轮回复的简表；转发给带等图标志的完整重载。 */
    void enqueue(String id /* 当前操作或消息关联标识 */, String account /* 入站微信账号，禁止缓存补齐 */, String talker /* 原始会话目标 */, String sender /* 真实发送者身份 */,
                 String question /* 原始用户请求正文 */, long at /* 来源消息单调时钟时刻 */, boolean send /* 入队发送许可 */, String imageData /* 用户图片载荷 */,
                 String voiceWav /* 入站语音载荷 */, String voiceTrans /* 微信提供的语音转写 */) {
        enqueue(id, account, talker, sender, question, at, send, imageData, voiceWav, voiceTrans, false, 0L);
    }

    /**
     * @param waitRecentImage 群里刚报过「图在路上」时为 true：
     *        在 worker 线程里最多等 RECENT_IMAGE_WAIT_MS，等图片解码完再生成。
     *        放在 worker 而不是桥线程等待，避免把 socket 读线程卡死（图片帧进不来）。
     */
    void enqueue(String id /* 当前操作或消息关联标识 */, String account /* 入站微信账号，禁止缓存补齐 */, String talker /* 原始会话目标 */, String sender /* 真实发送者身份 */,
                 String question /* 原始用户请求正文 */, long at /* 来源消息单调时钟时刻 */, boolean send /* 入队发送许可 */, String imageData /* 用户图片载荷 */,
                 String voiceWav /* 入站语音载荷 */, String voiceTrans /* 微信提供的语音转写 */, boolean waitRecentImage, long inboxId /* 消息流水标识 */) {
        // 兼容入口：统一从注册表取房间，保证一个 scope 只有一个对象
        enqueue(RoomRegistry.getOrCreate(account, talker), id, sender, question, at, send,
                imageData, voiceWav, voiceTrans, waitRecentImage, inboxId);
    }

    /** 收房间的入队入口：后续各环节都从 room 取身份，不再传裸串。 */
    void enqueue(RoomSession room /* 本轮所属房间 */, String id /* 当前操作或消息关联标识 */, String sender /* 真实发送者身份 */,
                 String question /* 原始用户请求正文 */, long at /* 来源消息单调时钟时刻 */, boolean send /* 入队发送许可 */, String imageData /* 用户图片载荷 */,
                 String voiceWav /* 入站语音载荷 */, String voiceTrans /* 微信提供的语音转写 */, boolean waitRecentImage, long inboxId /* 消息流水标识 */) {
        final RoomSession r /* 捕获给 worker */ = room != null ? room : RoomRegistry.getOrCreate("", "");
        try {
            jobs.execute(() -> {
                String img /* 等待得到的用户图片 */ = imageData;
                if (img == null && waitRecentImage) {
                    img = awaitRecentImage(r.talker(), sender);
                }
                new ReplyTurn(this, r, id, sender, question, at, send, img, voiceWav, voiceTrans, inboxId).run();
            });
        } catch (RejectedExecutionException e) {
            Log.i(BridgeServer.TAG, "drop: queue_full");
            rawHost.status("任务队列已满 · 已跳过");
        }
    }
    /** 实测图片从消息到解码完成约 7 秒，给 9 秒窗口；等到就立刻往下走。 */
    private static final long RECENT_IMAGE_WAIT_MS = 9_000L;
    private static final long RECENT_IMAGE_POLL_MS = 150L;

    /** 群里刚报过「图在路上」时最多等九秒，等到就随本轮一起送模型。 */
    private String awaitRecentImage(String talker /* 原始会话目标 */, String sender /* 真实发送者身份 */) {
        if (talker == null) return null;
        long deadline /* 等待图片的截止时刻 */ = SystemClock.elapsedRealtime() + RECENT_IMAGE_WAIT_MS;
        long started /* 等待开始的单调时刻 */ = SystemClock.elapsedRealtime();
        while (SystemClock.elapsedRealtime() < deadline) {
            RecentImageCache.Cached c /* 当前缓存图片记录 */ = RecentImageCache.peek(talker, sender, SystemClock.elapsedRealtime());
            if (c != null && SystemClock.elapsedRealtime() - c.at <= 15_000L) {
                Log.i(BridgeServer.TAG, "recent_img_wait hit after_ms=" + (SystemClock.elapsedRealtime() - started)
                        + " b64=" + c.b64.length());
                RecentImageCache.clearPending(talker);
                return "data:" + c.mime + ";base64," + c.b64;
            }
            try {
                Thread.sleep(RECENT_IMAGE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Log.i(BridgeServer.TAG, "recent_img_wait timeout after_ms=" + (SystemClock.elapsedRealtime() - started));
        RecentImageCache.clearPending(talker);
        return null;
    }

}
