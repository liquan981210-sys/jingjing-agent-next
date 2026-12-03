package fun.sdansku.jingjing;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机广播。
 *
 * Ubuntu chroot 只在已部署后自动挂载和启动；首次部署仍由 Skills 页面手动触发。
 */
public final class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            try {
                LinuxRuntime.Status status = LinuxRuntime.probe();
                if (!status.rootfs) {
                    Log.i(BridgeServer.TAG, "linux_boot skip: 未部署 rootfs");
                    return;
                }
                Log.i(BridgeServer.TAG, "linux_boot start mounted=" + status.mounted);
                String out = LinuxRuntime.mountAndStart(app, null);
                Log.i(BridgeServer.TAG, "linux_boot done len=" + (out == null ? 0 : out.length()));
            } catch (Throwable t) {
                Log.w(BridgeServer.TAG, "linux_boot fail " + t.getClass().getSimpleName());
            }
        }, "linux-boot");
        worker.start();
        // apt/bootstrap 可能耗时数分钟；不要让后台准备工作占住广播的超时窗口。
        pending.finish();
    }
}
