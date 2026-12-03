package fun.sdansku.jingjing;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 首次启动自动下发桥 token：新装 / 重装后微信侧没有握手 token 时，自动用 root 同步一次。
 *
 * 只在「本次安装还没成功自动同步过」时触发（成功才记标记，失败下次启动会再试），
 * 因此 Root 被拒不会白耗机会，直到真正同步成功；也可在设置页「连接 → 同步握手」手动重试。
 */
final class BridgeAutoSync {
    /** 防重标记键：一次安装成功同步后就不再自动打扰。 */
    private static final String KEY_DONE = "wechat_bridge_auto_sync_done";

    /** 工具类不创建实例。 */
    private BridgeAutoSync() {}

    /** 若本次安装还没成功自动同步过，就起后台线程下发一次 token（不阻塞服务启动）。 */
    static void maybeAutoSync(Context ctx /* 应用环境，通常是 WechatService */) {
        SharedPreferences p = ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        if (p.getBoolean(KEY_DONE, false)) return; // 已成功同步过，不再打扰
        new Thread(() -> {
            BridgeSync.Result r = BridgeSync.syncToWechat(ctx);
            android.util.Log.i(BridgeServer.TAG, "auto_sync_token ok=" + r.ok + " " + r.message);
            if (r.ok) {
                // 成功才记标记：Root 被拒/失败时下次启动会再试，直到真正同步成功
                ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_DONE, true).apply();
                try {
                    ctx.startService(new Intent(ctx, WechatService.class)
                            .setAction(WechatService.ACTION_RELOAD_TOKEN));
                } catch (RuntimeException ignored) {}
            }
        }, "jj-auto-sync-token").start();
    }
}
