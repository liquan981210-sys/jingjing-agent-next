package fun.sdansku.jingjing;

import android.util.Log;

/**
 * 入站日志与丢弃原因记录：把「为什么这条消息没被处理」写进流水和面板。
 *
 * 从 {@link MessagePipeline} 拆出来是因为这一块只做记录，不参与任何准入判断；
 * 但它被每一个闸门调用，集中一处才能保证原因字符串与翻译表不漂移。
 */
final class InboundLog {
    /** 日志标签，与入站管线保持一致。 */
    static final String TAG = BridgeServer.TAG;

    static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    /**
     * 所有「不处理这条消息」的出口都走这里，顺手把原因写进消息流水。
     * 白名单未命中时 inboxId 为 0，markSkip 找不到记录、也不会新建，
     * 所以未授权内容一条都不会进流水。
     */
    static void drop(long inboxId, String talker, String reason) {
        InboxStore.markSkip(inboxId, talker, ChatLog.reasonCn(reason));
        ChatLog.skip(talker, reason);
    }

    static void logIn(String raw, String body, String branch) {
        int len = raw == null ? 0 : raw.length();
        Log.i(TAG, "in len=" + len + " cmd=" + cmdLabel(body) + " branch=" + branch);
    }

    static String cmdLabel(String body) {
        if (body == null) return "none";
        String text = CommandRouter.strip(body);
        if (text.length() < 2) return "none";
        char first = text.charAt(0);
        if (first != '/' && first != '\uFF0F') return "none";
        int end = text.length();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\u3000' || Character.isWhitespace(ch)) {
                end = i;
                break;
            }
        }
        String token = text.substring(0, end);
        return token.length() <= 12 ? token : token.substring(0, 12);
    }
}
