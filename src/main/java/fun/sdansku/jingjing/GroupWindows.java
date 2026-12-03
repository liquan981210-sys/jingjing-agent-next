package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 群聊接话窗口：谁刚 @ 过我、之后多少秒内免 @ 也能接着聊。
 *
 * 从 {@link MessagePipeline} 拆出来是因为这是一份纯内存的短时状态，
 * 与入站闸门的其他判定无关；放在主类里会和一大堆配置解析混在一起。
 */
final class GroupWindows {
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> AT_WINDOW = new java.util.concurrent.ConcurrentHashMap<>();
    /** 窗口触发人：对话隔离用，窗口只接同一个人的后续消息。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> AT_SENDER = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 回复概率判定（与「追问必回 / 正聊着必回」一起工作）。
     * 在 debounce flush 回调与桥线程之间共用，需 synchronized。
     * p &gt;= 1 永不跳过；p &lt;= 0 总是跳过；否则刚跳过一跳（追问）或 3 分钟内刚回过话（warm）都不跳过，
     * 剩下的按 nextDouble() &gt;= p 决定跳过。
     */
    /** 群聊热聊主动接话：白名单群、近 3 分钟消息够多、过了冷却、概率命中才接。 */
    /** 记一次「这群刚被点名/@」，之后 N 秒内的群消息免 @ 自动接。 */
    static void noteAddressed(String talker, String sender) {
        if (talker == null) return;
        try {
            AT_WINDOW.put(talker, SystemClock.elapsedRealtime());
            if (sender != null && !sender.isEmpty()) AT_SENDER.put(talker, sender);
            if (AT_WINDOW.size() > 64) { AT_WINDOW.clear(); AT_SENDER.clear(); }
        } catch (Throwable ignored) {}
    }

    /** 供其它类调用：鲸鲸刚在群里发过言，也开启 N 秒接话窗口。 */
    static void noteAddressedStatic(String talker, String sender) { noteAddressed(talker, sender); }

    /** 是否处于「@ 之后 N 秒」窗口内；配置由调用方传入，避免持有实例状态。 */
    static boolean groupAtWindowHit(SharedPreferences prefs /* 当前配置 */, String talker /* 会话 */, String sender /* 发送者 */) {
        SharedPreferences p = prefs; // 由调用方传入的当前配置
        if (p == null || talker == null) return false;
        if (!p.getBoolean("wechat_group_auto_on", true)) return false;
        if (!p.getBoolean("wechat_group_at_window_on", true)) return false;
        int sec = Math.max(1, Math.min(120, p.getInt("wechat_group_at_window_sec", 10)));
        Long t = AT_WINDOW.get(talker);
        if (t == null || SystemClock.elapsedRealtime() - t > sec * 1000L) return false;
        // 对话隔离：窗口只接「同一个人的后续消息」，别 @ 完 A 却去接 B 的话题
        if (p.getBoolean("wechat_group_isolation", true)) {
            String want = AT_SENDER.get(talker);
            if (want != null && !want.isEmpty() && sender != null && !sender.isEmpty()
                    && !want.equals(sender)) return false;
        }
        return true;
    }

}
