package fun.sdansku.jingjing;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;

/**
 * 前台服务通知：渠道创建、内容摘要、前后台切换与刷新。
 *
 * 从 {@link WechatService} 拆出来是因为这一整块只与「通知栏怎么显示」有关：
 * 它不碰消息、不碰发送、也不知道回复策略，单独成类后服务本身只留调用点。
 */
final class ServiceNotify {
    /** 日志标签沿用服务日志。 */
    private static final String TAG = BridgeServer.TAG;
    /** 通知渠道标识，与历史版本保持一致，升级后不重建渠道。 */
    private static final String CHANNEL_ID = "jingjing_bridge";
    /** 通知标识，沿用桥端口号便于对照。 */
    private static final int NOTIF_ID = 38999;

    /** 所属服务，用于取上下文、配置与前台切换能力。 */
    private final WechatService service;
    /** 是否已经进入前台；未进入前台时刷新只记日志不做通知。 */
    private boolean foregrounded;

    /** 绑定所属服务。 */
    ServiceNotify(WechatService service /* 所属服务 */) {
        this.service = service;
    }

    /** 是否已经进入前台。 */
    boolean isForegrounded() {
        return foregrounded;
    }

    /** 服务销毁时清掉前台标记。 */
    void markStopped() {
        foregrounded = false;
    }

    /** 创建通知渠道；重复调用是幂等的。 */
    void ensureChannel() {
        NotificationManager manager = (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "鲸鲸本地桥", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setDescription("保持 38999 本地桥与状态显示");
        manager.createNotificationChannel(channel);
    }

    /** 通知栏的一句话摘要：连接状态、自动回复开关与今日回复数。 */
    String summary() {
        SharedPreferences prefs = service.prefs();
        if (!service.bridge.hasToken()) return "缺少握手 token · 桥拒绝连接";
        boolean connected /* 桥是否已握手 */ = prefs.getBoolean("wechat_connected", false);
        boolean enabled /* 自动回复是否开启 */ = prefs.getBoolean("wechat_enabled", false);
        String head /* 状态前半段 */ = connected
                ? (enabled ? "已连接 · 自动回复开" : "已连接 · 自动回复关")
                : "等待微信握手";
        return head + " · 今日已回 " + service.repliesToday() + " 条";
    }

    /** 构建常驻通知。 */
    private Notification build(String line /* 显示文本 */) {
        PendingIntent pending = PendingIntent.getActivity(
                service, 0, new Intent(service, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(service, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("鲸鲸智能体")
                .setContentText(line)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pending)
                .build();
    }

    /** 切到前台并挂常驻通知。 */
    void promoteForeground(String line /* 显示文本 */) {
        Notification notification = build(line);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                service.startForeground(NOTIF_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                service.startForeground(NOTIF_ID, notification);
            }
            foregrounded = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "fgs_skip " + e.getClass().getSimpleName());
        }
    }

    /** 刷新通知内容；尚未进入前台时什么都不做。 */
    void refresh() {
        if (!foregrounded) return;
        NotificationManager manager = (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        try {
            manager.notify(NOTIF_ID, build(summary()));
        } catch (RuntimeException ignored) {
        }
    }
}