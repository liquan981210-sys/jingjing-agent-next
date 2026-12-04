package fun.sdansku.jingjing;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONArray;

/**
 * 一个对话一个房间（对标 MaiBot 的 ChatStream）。
 *
 * <p>只负责“房间身份 + 委托”：scope 由 {@link ScopeKey} 生成并校验，存储仍由
 * {@link ConversationStore} / {@link MemoryStore} / {@link AmbientContext} 负责，
 * 这里不重写任何存储逻辑，只把本房间的 scope 传下去。
 */
final class RoomSession {

    /** 规范会话键：wechat:&lt;账号&gt;:&lt;会话&gt;。 */
    private final String scope;
    /** 原始会话目标（wxid 或 xxx@chatroom）。 */
    private final String talker;
    /** 入站微信账号。 */
    private final String account;
    /** 最近一次活跃的单调时钟（用于注册表淘汰）。 */
    private volatile long lastActiveMs;

    RoomSession(String scope, String talker, String account) {
        this.scope = scope;
        this.talker = talker;
        this.account = account;
        this.lastActiveMs = SystemClock.elapsedRealtime();
    }

    String scope() { return scope; }

    String talker() { return talker; }

    String account() { return account; }

    long lastActiveMs() { return lastActiveMs; }

    /** 标记本轮活跃。 */
    void touch() { lastActiveMs = SystemClock.elapsedRealtime(); }

    /** 本房间的滚动对话历史。 */
    JSONArray history(ConversationStore store) {
        return store.history(scope);
    }

    /** 记录一轮问答到本房间历史。 */
    void saveTurn(ConversationStore store, String user, String assistant) {
        store.addTurn(scope, user, assistant);
    }

    /** 清空本房间：对话历史、长期记忆、群背景三处一次清干净。 */
    void clear(Context context) {
        ConversationStore conversations = new ConversationStore(context);
        try {
            conversations.clear(scope);
        } finally {
            conversations.close();
        }
        MemoryStore memory = new MemoryStore(context);
        try {
            memory.clearScope(scope);
        } finally {
            memory.close();
        }
        AmbientContext.clear(talker);
    }
}