package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.List;

/** 保存单次回复的原始身份和阶段状态，编排准备、模型与出站。 */
final class ReplyTurn {
    /** 当前操作或消息关联标识。 */
    String id /* 当前操作或消息关联标识 */;
    /** 入站微信账号，禁止缓存补齐。 */
    String account /* 入站微信账号，禁止缓存补齐 */;
    /** 原始会话目标。 */
    String talker /* 原始会话目标 */;
    /** 真实发送者身份。 */
    String sender /* 真实发送者身份 */;
    /** 原始用户请求正文。 */
    String question /* 原始用户请求正文 */;
    /** 来源消息单调时钟时刻。 */
    long at /* 来源消息单调时钟时刻 */;
    /** 入队发送许可。 */
    boolean send /* 入队发送许可 */;
    /** 用户图片载荷。 */
    String imageData /* 用户图片载荷 */;
    /** 入站语音载荷。 */
    String voiceWav /* 入站语音载荷 */;
    /** 微信提供的语音转写。 */
    String voiceTrans /* 微信提供的语音转写 */;
    /** 消息流水标识。 */
    long inboxId /* 消息流水标识 */;
    /** 应用环境，用于本地存储与素材读取。 */
    Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 带身份门禁的宿主接口。 */
    ReplyBoundaryHost host /* 带身份门禁的宿主接口 */;
    /** 当前任务的engine组件。 */
    ReplyEngine engine;
    /** 当前会话历史存储。 */
    ConversationStore store /* 当前会话历史存储 */;
    /** 当前会话长期记忆存储。 */
    MemoryStore memory /* 当前会话长期记忆存储 */;
    /** 账号与会话作用域。 */
    String scope /* 账号与会话作用域 */;
    /** 当前任务的summaryConfig组件。 */
    ConfigVault.Snapshot summaryConfig;
    /** 当前任务的summarize组件。 */
    boolean summarize;
    /** 本次模型返回及消耗统计。 */
    ModelClient.ReplyResult usedResult /* 本次模型返回及消耗统计 */;
    /** 实际使用的模型名称。 */
    String usedModel /* 实际使用的模型名称 */;
    /** 实际使用的主备调用来源。 */
    String usedSrc /* 实际使用的主备调用来源 */;
    /** 本轮生成开始时间。 */
    long genStartMs /* 本轮生成开始时间 */;
    /** 当前任务的noAt组件。 */
    boolean noAt;
    /** 加密模型配置读取器。 */
    ConfigVault vault /* 加密模型配置读取器 */;
    /** 本轮绑定的模型配置。 */
    ConfigVault.Snapshot config /* 本轮绑定的模型配置 */;
    /** 生成开始时读取的配置引用。 */
    SharedPreferences before /* 生成开始时读取的配置引用 */;
    /** 是否取消人工打字延迟。 */
    boolean fast /* 是否取消人工打字延迟 */;
    /** 当前请求是否来自语音。 */
    boolean isVoiceTurn /* 当前请求是否来自语音 */;
    /** 当前会话人设与发送模式。 */
    ChatRuleStore.Rule chatRule /* 当前会话人设与发送模式 */;
    /** 本轮实际使用的人设。 */
    String effectivePersona /* 本轮实际使用的人设 */;
    /** 本轮生成时发送许可。 */
    boolean effectiveSend /* 本轮生成时发送许可 */;
    /** 注入知识和记忆后的模型输入。 */
    String input /* 注入知识和记忆后的模型输入 */;
    /** 工具闭包引用的长期记忆。 */
    MemoryStore memRef /* 工具闭包引用的长期记忆 */;
    /** 工具闭包绑定的会话作用域。 */
    String scopeRef /* 工具闭包绑定的会话作用域 */;
    /** 可用图片素材标签。 */
    String tagsHint /* 可用图片素材标签 */;
    /** 生图接口地址。 */
    String imgEp /* 生图接口地址 */;
    /** 生图模型名称。 */
    String imgModel /* 生图模型名称 */;
    /** 生图接口是否已配置。 */
    boolean hasImgGen /* 生图接口是否已配置 */;
    /** 生成时外发能力快照，最终仍复查门禁。 */
    boolean allowImgSend /* 生成时外发能力快照，最终仍复查门禁 */;
    /** 工具闭包绑定的原始请求。 */
    String questionRef /* 工具闭包绑定的原始请求 */;
    /** 本轮是否由拍一拍触发。 */
    boolean isPatTurn /* 本轮是否由拍一拍触发 */;
    /** 本轮表情发送概率。 */
    int emojiChance /* 本轮表情发送概率 */;
    /** 是否启用表情诊断日志。 */
    boolean emojiDebug /* 是否启用表情诊断日志 */;
    /** 本轮可发送表情候选。 */
    java.util.List<String> emojiPoolRef /* 本轮可发送表情候选 */;
    /** 本轮表情概率是否命中。 */
    boolean emojiHit /* 本轮表情概率是否命中 */;
    /** 给模型的表情候选描述。 */
    String emojiHint /* 给模型的表情候选描述 */;
    /** 本轮所属房间（身份与生命周期由注册表统一管理）。 */
    RoomSession room /* 本轮所属房间 */;
    /** 本轮工具能力与执行入口。 */
    ModelClient.ToolContext toolCtx /* 本轮工具能力与执行入口 */;
    /** 本轮实际发出的 user 内容（含 runtime_context），历史库按原样落盘。 */
    String sentUser /* 发送版 user 内容 */;
    /** 备用模型配置。 */
    ConfigVault.Snapshot backup /* 备用模型配置 */;
    /** 备用模型配置是否完整。 */
    boolean backupReady /* 备用模型配置是否完整 */;
    /** 当前会话滚动历史。 */
    JSONArray history /* 当前会话滚动历史 */;
    /** 当前群背景与情绪提示。 */
    String ambient /* 当前群背景与情绪提示 */;
    /** 模型完整回答正文。 */
    String answer /* 模型完整回答正文 */;
    /** 本轮结构化交付已发送的气泡数（send_messages）。 */
    volatile int bubblesSent;
    /** 本轮明确选择沉默（no_reply）。 */
    volatile boolean silent;
    /** 出站完整完成才允许登记全文，不由提交状态推导。 */
    boolean completed;
    /** 模型是否已有增量或完成。 */
    java.util.concurrent.atomic.AtomicBoolean modelDone /* 模型是否已有增量或完成 */;
    /** 本轮是否已领取占位发送机会。 */
    java.util.concurrent.atomic.AtomicBoolean said /* 本轮是否已领取占位发送机会 */;
    /** 模型是否已经发送表情。 */
    java.util.concurrent.atomic.AtomicBoolean emojiSentByModel /* 模型是否已经发送表情 */;
    /** 本轮工具是否产生不可重复副作用。 */
    java.util.concurrent.atomic.AtomicBoolean sideEffectFired /* 本轮工具是否产生不可重复副作用 */;
    /** 当前任务素材处理组件。 */
    ReplyMedia media /* 当前任务素材处理组件 */;
    /** 当前任务读取及高权限工具组件。 */
    ReplyQueries queries /* 当前任务读取及高权限工具组件 */;
    /** 记忆召回与向量处理组件。 */
    ReplyMemory memoryOps /* 记忆召回与向量处理组件 */;
    /** 本轮SSE首字观察和占位计时器。 */
    ReplyStreaming stream /* 本轮SSE首字观察和占位计时器 */;
    /** 建立原始身份，不从缓存补齐缺失身份；scope 一律取自房间。 */
    ReplyTurn(ReplyEngine engine, RoomSession room /* 本轮所属房间 */, String id /* 当前操作或消息关联标识 */, String sender /* 真实发送者身份 */,
              String question /* 原始用户请求正文 */, long at /* 来源消息单调时钟时刻 */, boolean send /* 入队发送许可 */, String imageData /* 用户图片载荷 */, String voiceWav /* 入站语音载荷 */,
              String voiceTrans /* 微信提供的语音转写 */, long inboxId /* 消息流水标识 */) {
        this.engine = engine; this.context = engine.context;
        this.room = room;
        String account /* 房间所属账号 */ = room == null ? "" : room.account();
        String talker /* 房间会话目标 */ = room == null ? "" : room.talker();
        this.id = id; this.account = account; this.talker = talker; this.sender = sender;
        this.scope = room == null ? null : room.scope();
        this.question = question; this.at = at; this.send = send; this.imageData = imageData;
        this.voiceWav = voiceWav; this.voiceTrans = voiceTrans; this.inboxId = inboxId;
        this.host = new ReplyBoundaryHost(engine.rawHost, account, talker, sender, at, send);
        this.media = new ReplyMedia(context, host, account);
        this.queries = new ReplyQueries(context, host, account);
        this.memoryOps = new ReplyMemory(context);
        this.stream = new ReplyStreaming(this);
    }
    /** 按准备、模型、出站阶段执行；任何阶段失败都停止后续副作用。 */
    void run() {
        genStartMs = System.currentTimeMillis();
        usedModel = ""; usedSrc = "";
        if (!host.readAllowed(talker)) { host.status("任务身份或会话权限已失效"); return; }
        if (question != null && question.startsWith("\u0001NOAT\u0001")) {
            question = question.substring("\u0001NOAT\u0001".length()); noAt = true;
        }
        store = new ConversationStore(context); memory = new MemoryStore(context);
        try {
            if (!ReplyPreparation.prepare(this)) return;
            toolCtx = new ReplyTools(this);
            ReplyPreparation.context(this);
            if (!ReplyModel.generate(this)) return;
            ReplyDelivery.finish(this);
        } catch (Exception failure /* 本轮处理异常 */) {
            InboxStore.markFailed(inboxId, talker, "处理异常", failure.getClass().getSimpleName(),
                    usedModel, usedSrc, System.currentTimeMillis() - genStartMs, usedResult);
            host.status("微信任务未完成");
        } finally {
            engine.acknowledgements.finish(id, sentUser != null ? sentUser : question, answer, scope,
                    !completed || stream.failed, config);
            store.close();

            memory.close();
        }
    }

}
