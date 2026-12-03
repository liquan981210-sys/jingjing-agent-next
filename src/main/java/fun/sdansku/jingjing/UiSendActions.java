package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

/**
 * 设置页与控制面板的点按发送：拍一拍、发表情、发素材图。
 *
 * 这些动作由用户当场点按触发，没有「一轮回复任务」可以绑定，所以走
 * {@link LiveSendGate#manualAllowed} 这条实时判定：桥在、会话在白名单、会话没静音，
 * 就允许发；人工操作本身是用户意图，不受「自动发送」总开关约束。
 */
final class UiSendActions {
    /** 日志标签沿用服务日志，便于同一条 logcat 里对照。 */
    private static final String TAG = BridgeServer.TAG;

    /** 控件层能提供的能力，由服务实现。 */
    interface Host {
        /** 桥是否已握手在线。 */
        boolean connected();
        /** 当前配置。 */
        android.content.SharedPreferences prefs();
        /** 当前登录账号，用于读取素材与库。 */
        String account();
        /** 面板状态文案。 */
        void status(String text);
        /** 发拍一拍帧。 */
        boolean sendPat(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */);
        /** 发表情帧。 */
        boolean sendEmoji(String id /* 消息键 */, String talker /* 会话 */, String md5 /* 素材标识 */);
        /** 发图片帧。 */
        boolean sendImage(String id /* 消息键 */, String talker /* 会话 */, String b64 /* 图片载荷 */, boolean raw /* 原图标志 */);
    }

    /** 工具类不创建实例。 */
    private UiSendActions() {}

    /** 人工拍一拍；被静音或不在白名单就直接拒绝并留日志。 */
    static void sendPat(Host host /* 服务能力 */, String talker /* 会话 */, String user /* 被拍者 */) {
        if (talker == null || talker.isEmpty()) return;
        if (!allowed(host, talker, "pat")) return;
        host.sendPat("ui_pat_" + System.currentTimeMillis(), talker, user == null ? "" : user);
    }

    /** 人工发表情；本地有原图就按图片发，没有才走微信收藏通道。 */
    static void sendEmoji(Host host /* 服务能力 */, Context context /* 应用环境 */,
                          String talker /* 会话 */, String md5 /* 素材标识 */) {
        if (md5 == null || talker == null || talker.isEmpty()) return;
        if (!allowed(host, talker, "emoji")) return;
        final String account /* 读取素材用的账号 */ = host.account();
        new Thread(() -> {
            byte[] raw /* 本地素材原图 */ = EmojiFileStore.readOriginal(
                    context, account, md5, EmojiLibrary.MAX_SRC_BYTES);
            if (raw != null && raw.length > 0) {
                String b64 /* 图片载荷 */ = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
                host.sendImage("emojiimg_" + System.currentTimeMillis(), talker, b64, false);
            } else {
                host.sendEmoji("ui_" + System.currentTimeMillis(), talker, md5);
            }
        }, "ui-emoji-send").start();
    }

    /** 人工发素材库图片。 */
    static void sendMedia(Host host /* 服务能力 */, Context context /* 应用环境 */,
                          String talker /* 会话 */, String mediaId /* 素材标识 */) {
        if (talker == null || talker.isEmpty()) return;
        if (!allowed(host, talker, "media")) return;
        new Thread(() -> {
            MediaLibrary.Item item /* 选中的素材 */ = MediaLibrary.findByIdOrTag(context, mediaId);
            String b64 /* 图片载荷 */ = MediaLibrary.readBase64(context, item);
            if (b64 != null) {
                host.sendImage("manual_" + System.currentTimeMillis(), talker, b64, false);
            }
        }, "ui-media-send").start();
    }

    /** 人工发送是否放行；被拒时记一条可诊断日志。 */
    private static boolean allowed(Host host /* 服务能力 */, String talker /* 会话 */, String kind /* 动作类型 */) {
        boolean ok /* 实时判定结果 */ = LiveSendGate.manualAllowed(host.prefs(), talker, host.connected());
        if (!ok) Log.i(TAG, "ui_send_denied kind=" + kind + " talker=" + ChatLog.shortName(talker));
        return ok;
    }
}