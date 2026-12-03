package fun.sdansku.jingjing;

import android.content.Context;

import java.util.function.Consumer;

/**
 * 工具箱（Ubuntu chroot）的操作分发：探测、部署、启动、停止、修复、清缓存。
 *
 * 从 {@link WebBridge} 拆出来是因为这是一张纯粹的「操作名 → 调用」映射表，
 * 与桥接、线程调度无关；拆开后新增一个操作只改这里。
 */
final class LinuxCommand {
    /** 工具类不创建实例。 */
    private LinuxCommand() {}

    /**
     * 执行一个工具箱操作。
     * @param op 操作名；未知操作返回 null
     * @param progress 进度播报回调
     * @return 结果文本，或 null 表示操作名无效
     */
    static String run(Context ctx /* 应用环境 */, String op /* 操作名 */, Consumer<String> progress /* 进度播报 */) {
        switch (op) {
            case "probe":
                return LinuxRuntime.probe().text();
            case "provision":
                progress.accept("正在部署 Ubuntu，约 96 MB，请耐心等待…");
                return LinuxRuntime.provision(ctx, null) + "\n\n" + LinuxRuntime.probe().text();
            case "start":
                progress.accept("正在挂载并启动容器…");
                return LinuxRuntime.mountAndStart(ctx, null) + "\n\n" + LinuxRuntime.probe().text();
            case "stop":
                progress.accept("正在停止并卸载…");
                return LinuxRuntime.stop(ctx, null) + "\n\n" + LinuxRuntime.probe().text();
            case "repair":
                progress.accept("正在修复工具箱…");
                return LinuxRuntime.repairToolbox(ctx, null) + "\n\n" + LinuxRuntime.probe().text();
            case "clean":
                progress.accept("正在清理 apt 缓存…");
                return LinuxRuntime.cleanCache();
            default:
                return null;
        }
    }
}
