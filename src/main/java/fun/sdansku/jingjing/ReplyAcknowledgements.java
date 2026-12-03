package fun.sdansku.jingjing;

import android.content.Context;
import android.os.SystemClock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 回复回执账本，先登记、后发送，正文与全部确认齐备才保存一次。 */
final class ReplyAcknowledgements {
    /** 一轮完整回复与所有片段共享的记录。 */
    private static final class Entry {
        /** 所属原始会话。 */
        String talker /* 原始会话目标 */;
        /** 面板流水标识。 */
        long inboxId /* 消息流水标识 */;
        /** 首次登记单调时间。 */
        long started /* 等待开始的单调时刻 */;
        /** 全文的会话作用域。 */
        String scope /* 账号与会话作用域 */;
        /** 原始用户输入。 */
        String user /* 目标用户身份 */;
        /** 校验完成后的完整回答。 */
        String answer /* 模型完整回答正文 */;
        /** 生成时绑定的模型配置，用于保留原有向量与总结功能。 */
        ConfigVault.Snapshot config /* 本轮绑定的模型配置 */;
        /** 独立可测的ack汇合状态。 */
        final ReplyAckState state /* 操作状态 */ = new ReplyAckState();
    }
    /** 应用环境，用于实例化实际会话存储。 */
    private final Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 面板事件的原始宿主。 */
    private final ReplyEngine.Host host /* 带身份门禁的宿主接口 */;
    /** 任务根标识到完整记录。 */
    private final Map<String, Entry> turns /* 待总结的最近对话 */ = new LinkedHashMap<>();
    /** 每个片段回执标识对应的任务。 */
    private final Map<String, String> receipts = new LinkedHashMap<>();
    /** 落库不阻塞桥回执线程。 */
    private final ExecutorService saver = Executors.newSingleThreadExecutor();

    /** 绑定应用存储与回执事件宿主。 */
    ReplyAcknowledgements(Context context /* 应用 */, ReplyEngine.Host host /* 面板宿主 */) {
        this.context = context;
        this.host = host;
    }
    /** 首片前登记完整任务，不提前声称已回复。 */
    synchronized void begin(String id /* 根消息标识 */, String talker /* 原始目标 */, long inboxId /* 流水号 */) {
        if (turns.containsKey(id)) return;
        Entry entry /* 完整回复回执记录 */ = new Entry(); // 尚无完整文本的任务记录
        entry.talker = talker;
        entry.inboxId = inboxId;
        entry.started = SystemClock.elapsedRealtime();
        turns.put(id, entry);
        removeExpired();
    }
    /** 每片发送前登记，允许发送方法内部立即同步回ack。 */
    synchronized void register(String root /* 来源任务 */, String id /* 本片标识 */) {
        Entry entry /* 完整回复回执记录 */ = turns.get(root); // 此片所属完整回复
        if (entry == null) throw new IllegalStateException("回复片段未登记任务");
        entry.state.register(id);
        receipts.put(id, root);
    }
    /** 查询回执原目标。 */
    synchronized String talkerOf(String id /* 回执标识 */) {
        Entry entry /* 完整回复回执记录 */ = turns.get(receipts.get(id)); // 与回执绑定的任务记录
        return entry == null ? "" : entry.talker;
    }
    /** 保存微信接受结果；正文未完成时只保留确认。 */
    synchronized void ack(String id /* 回执标识 */, boolean queued /* 微信确认结果 */) {
        String root /* 任务根回执标识 */ = receipts.get(id); // 不从当前账号推导归属
        Entry entry /* 完整回复回执记录 */ = turns.get(root); // 尚未回收的原任务
        if (entry == null) return;
        entry.state.ack(id, queued);
        if (!queued) InboxStore.markSendResult(entry.inboxId, entry.talker, false, "微信拒绝提交");
        saveIfComplete(root, entry);
    }
    /** 尾段提交和最终正文校验完成后提供完整文本。 */
    synchronized void finish(String id /* 根标识 */, String user /* 用户输入 */, String answer /* 完整回答 */,
                             String scope /* 会话作用域 */, boolean failed /* 任务是否失败 */,
                             ConfigVault.Snapshot config /* 生成时模型配置 */) {
        Entry entry /* 完整回复回执记录 */ = turns.get(id); // 未发送或已被清理的任务无需记录
        if (entry == null) return;
        entry.user = user;
        entry.answer = answer;
        entry.scope = scope;
        entry.config = config;
        entry.state.finish(failed || answer == null || scope == null);
        saveIfComplete(id, entry);
        if (failed) remove(id);
    }
    /** 只有全部确认才保存全文，并在保存前原子领取一次。 */
    private void saveIfComplete(String id /* 根标识 */, Entry entry /* 待汇合记录 */) {
        if (!entry.state.claim()) return;
        remove(id);
        InboxStore.markSendResult(entry.inboxId, entry.talker, true, "全部片段已被微信接受");
        host.onSentResult(id, entry.talker, true, SystemClock.elapsedRealtime() - entry.started, entry.answer);
        saver.execute(() -> {
            ConversationStore store /* 当前会话历史存储 */ = new ConversationStore(context); // 独立线程的会话数据库
            try { store.addTurn(entry.scope, entry.user, entry.answer); }
            finally { store.close(); }
            MemoryStore memory /* 当前会话长期记忆存储 */ = new MemoryStore(context); // ack后才写入完整长期记忆
            try {
                ReplyMemory operations = new ReplyMemory(context); // 保留向量化与每十轮总结职责
                String memoryUser = PromptCacheBuilder.stripRuntimeContext(entry.user);
                if (operations.saveTurn(memory, entry.scope, memoryUser, entry.answer, entry.config)) {
                    ReplyMemory.writeSummary(memory, entry.scope, entry.config);
                }
            } finally { memory.close(); }
        });
    }
    /** 清理已完成或失败任务，取消所有片段映射。 */
    private void remove(String id /* 任务根标识 */) {
        turns.remove(id);
        receipts.entrySet().removeIf(receipt /* 片段到任务映射 */ -> id.equals(receipt.getValue()));
    }
    /** 只在新任务进入时清掉已不可能发送的80秒任务，不伪造失败ack。 */
    private void removeExpired() {
        for (String id /* 当前操作或消息关联标识 */ : new java.util.ArrayList<>(turns.keySet())) { // 拷贝后安全删除过期项
            if (SystemClock.elapsedRealtime() - turns.get(id).started > 80_000L) remove(id);
        }
    }
    /** 关闭落库线程，已提交保存任务正常完成。 */
    void shutdown() { saver.shutdown(); }
}
