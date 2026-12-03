package fun.sdansku.jingjing;

import android.content.SharedPreferences;

/**
 * 实时外发门禁：面向「此刻」的通用检查，不绑定某一轮回复任务。
 *
 * 谁需要它：外部大脑通道（{@link AgentLink}）和主动发言（{@link ProactiveEngine}）都在
 * 收到请求的当下直接发消息，没有任务身份可以固化。它们过去只依赖桥的发送返回值，
 * 于是「关掉总开关」「撤白名单」之后仍可能把消息发出去。
 *
 * 与 {@link ReplyBoundaryHost} 的分工：那边管一轮回复从头到尾的身份不漂移，
 * 这边只管提交这一刹那配置是否仍然允许。
 */
final class LiveSendGate {
    /** 工具类不创建实例。 */
    private LiveSendGate() {}

    /**
     * 现在能不能往这个会话发消息。
     * @param prefs 当前配置，调用方每次现读，不接受缓存副本
     * @param talker 目标会话
     * @param connected 桥是否已握手在线
     * @return 全部条件满足才可发送
     */
    static boolean allowed(SharedPreferences prefs /* 最新配置 */, String talker /* 目标会话 */,
                           boolean connected /* 桥是否在线 */) {
        if (prefs == null || !connected) return false;
        if (talker == null || talker.isEmpty() || !talker.equals(talker.trim())) return false;
        if (!prefs.getBoolean("wechat_enabled", false)) return false;
        if (!prefs.getBoolean("wechat_auto_send", false)) return false;
        String account /* 当前登录账号，不接受占位 */ = prefs.getString("wechat_account", "");
        if (account.isEmpty() || "self".equals(account) || "unknown".equals(account)) return false;
        ChatRuleStore.Rule rule /* 该会话的发送模式 */ = ChatRuleStore.get(prefs, talker);
        if ("off".equals(rule.mode) || "preview".equals(rule.mode)) return false;
        return InboundWhitelist.allowHit(
                InboundWhitelist.allowedEntries(prefs.getString("wechat_allow", "")), account, talker);
    }

    /**
     * 人工点按的发送（设置页发图、发表情、拍一拍）能不能发。
     * 与 {@link #allowed} 的区别：人工操作本身就是用户意图，不受「自动发送」开关约束，
     * 但仍要求桥在线、会话在白名单、该会话没有被静音。
     * @param prefs 当前配置
     * @param talker 目标会话
     * @param connected 桥是否已握手在线
     * @return 全部条件满足才可发送
     */
    static boolean manualAllowed(SharedPreferences prefs /* 最新配置 */, String talker /* 目标会话 */,
                                 boolean connected /* 桥是否在线 */) {
        if (prefs == null || !connected) return false;
        if (talker == null || talker.isEmpty() || !talker.equals(talker.trim())) return false;
        if (!prefs.getBoolean("wechat_enabled", false)) return false;
        String account /* 当前登录账号，不接受占位 */ = prefs.getString("wechat_account", "");
        if (account.isEmpty() || "self".equals(account) || "unknown".equals(account)) return false;
        ChatRuleStore.Rule rule /* 该会话的发送模式 */ = ChatRuleStore.get(prefs, talker);
        if ("off".equals(rule.mode)) return false;
        return InboundWhitelist.allowHit(
                InboundWhitelist.allowedEntries(prefs.getString("wechat_allow", "")), account, talker);
    }
}