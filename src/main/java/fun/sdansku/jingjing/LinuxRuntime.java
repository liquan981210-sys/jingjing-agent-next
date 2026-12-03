package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * 本地 Linux 运行时（A 方案：不依赖 Magisk 模块）。
 *
 * rootfs 以 tar.xz 形式内置在 APK 里：
 *   provision()     用 busybox tar 解包到 /data/local/linux/chroot-linux-ubuntu，
 *                   并顺手装好本地工具箱（server.py）、修好 PATH、写 DNS
 *   mountAndStart() 自己挂 /dev /proc /sys /run /system /apex /data 子目录 /sdcard，
 *                   再拉起工具箱（assets/linux-up.sh）
 *   stop()          杀 chroot 内进程并卸载全部挂载（assets/linux-down.sh）
 *   probe()         状态检查，给设置页和开机广播用
 *
 * 只用到 root 和 busybox（Magisk/KernelSU 自带），不需要额外刷模块。
 */
final class LinuxRuntime {

    private static final String TAG = BridgeServer.TAG;

    static final String ROOTFS = "/data/local/linux/chroot-linux-ubuntu";
    static final String STAGE = "/data/local/linux/.stage";
    static final String MODULE = "/data/adb/modules/ChrootLinux";

    private static final String ASSET_TAR = "rootfs-ubuntu.tar.xz";
    private static final String ASSET_UP = "linux-up.sh";
    private static final String ASSET_DOWN = "linux-down.sh";
    private static final String ASSET_PY = "jjtools-server.py";
    private static final String ASSET_PY_CFG = "jjtools-config.json";

    // su -c from an app does not inherit KernelSU's module-script PATH; check its bundled binary directly.
    private static final String BUSYBOX_LOOKUP =
            "BB=/data/adb/ksu/bin/busybox; [ -x \"$BB\" ] || BB=/data/adb/magisk/busybox; [ -x \"$BB\" ] || BB=$(command -v busybox 2>/dev/null)\n";

    interface Sink {
        void line(String text);
    }

    static final class Status {
        boolean rootfs;
        boolean mounted;
        boolean toolbox;
        boolean busybox;
        boolean module;

        String text() {
            StringBuilder b = new StringBuilder();
            b.append(rootfs ? "Ubuntu：已部署" : "Ubuntu：未部署");
            b.append(" · 挂载：").append(mounted ? "已挂载" : "未挂载");
            b.append('\n').append("工具箱：").append(toolbox ? "运行中 :38977" : "未运行");
            b.append(" · busybox：").append(busybox ? "有" : "缺");
            if (module) b.append("\n（检测到旧的 ChrootLinux 模块，可停用，本版已不需要）");
            if (!busybox) b.append("\n！未找到可用 BusyBox（已检查 KernelSU/Magisk 内置路径与 PATH）；请确认 root 管理器正常，只有确实未提供内置 BusyBox 时才需另行安装");
            return b.toString();
        }
    }

    private LinuxRuntime() {}

    /**
     * 工具箱 Bearer token：存在 prefs 里，部署/修复时写进 chroot 的 /opt/jjtools/token。
     *
     * 服务端不再硬编码 token —— 硬编码的值跟着 APK 公开分发，等于没有鉴权。
     * 这里为空就随机生成一次并存回 prefs，两边始终一致。
     */
    static String toolToken(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        String t = p.getString("wechat_remote_tools_token", "").trim();
        if (!t.isEmpty()) return t;
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        t = android.util.Base64.encodeToString(b,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        p.edit().putString("wechat_remote_tools_token", t).apply();
        Log.i(TAG, "tool_token generated len=" + t.length());
        return t;
    }

    // ------------------------------------------------------------------ 状态

    static Status probe() {
        Status st = new Status();
        String script =
                "R=" + ROOTFS + "\n"
                        + "[ -f \"$R/etc/os-release\" ] && [ -x \"$R/bin/bash\" ] && echo ROOTFS=1\n"
                        + "grep -q \"$R/proc \" /proc/mounts && echo MOUNTED=1\n"
                        + "[ -d " + MODULE + " ] && echo MODULE=1\n"
                        + BUSYBOX_LOOKUP
                        + "[ -x \"$BB\" ] && echo BUSYBOX=1\n"
                        + "[ -n \"$BB\" ] && \"$BB\" nc -z 127.0.0.1 38977 >/dev/null 2>&1 && echo TOOLBOX=1\n"
                        + "true\n";
        for (String raw : exec(script, 20_000L, null).split("\n")) {
            String t = raw.trim();
            if (t.equals("ROOTFS=1")) st.rootfs = true;
            else if (t.equals("MOUNTED=1")) st.mounted = true;
            else if (t.equals("MODULE=1")) st.module = true;
            else if (t.equals("BUSYBOX=1")) st.busybox = true;
            else if (t.equals("TOOLBOX=1")) st.toolbox = true;
        }
        return st;
    }

    // ------------------------------------------------------------------ 部署

    static String provision(Context ctx, Sink sink) {
        File tar = new File(ctx.getCacheDir(), ASSET_TAR);
        File py = new File(ctx.getCacheDir(), ASSET_PY);
        File cfg = new File(ctx.getCacheDir(), ASSET_PY_CFG);
        File plugDir = new File(ctx.getCacheDir(), "jjtools-tools");
        try {
            copyAsset(ctx, ASSET_TAR, tar, sink);
            copyAsset(ctx, ASSET_PY, py, null);
            copyAsset(ctx, ASSET_PY_CFG, cfg, null);
            copyAssetDir(ctx, "jjtools-tools", plugDir);
        } catch (Exception e) {
            Log.w(TAG, "linux_asset_fail " + e.getClass().getSimpleName());
            return "内置文件释放失败：" + e.getClass().getSimpleName();
        }
        if (tar.length() < 1024) return "内置 rootfs 不完整（" + tar.length() + " 字节）";

        String script = BUSYBOX_LOOKUP
                        + "[ -x \"$BB\" ] || { echo '找不到可用 BusyBox（已检查 KernelSU/Magisk 内置路径与 PATH），无法解包'; exit 3; }\n"
                        + "R=" + ROOTFS + "\n"
                        + "if [ -f \"$R/etc/os-release\" ] && [ -x \"$R/bin/bash\" ]; then echo '已存在完整 rootfs，跳过解包（想重装请先删除）'; exit 0; fi\n"
                        + "if [ -d \"$R\" ]; then echo '发现不完整 rootfs，移到 $R.broken 后重装'; rm -rf \"$R.broken\"; mv \"$R\" \"$R.broken\" 2>/dev/null; fi\n"
                        + "mkdir -p /data/local/linux\n"
                        + "S=" + STAGE + "\n"
                        + "rm -rf \"$S\"; mkdir -p \"$S\"\n"
                        + "echo '开始解包（约 96 MB，请耐心等）…'\n"
                        + "\"$BB\" tar -xJf '" + tar.getAbsolutePath() + "' -C \"$S\" || { echo '解包失败'; rm -rf \"$S\"; exit 4; }\n"
                        + "[ -d \"$S/rootfs-ubuntu/usr/bin\" ] || { echo '解包结构异常'; rm -rf \"$S\"; exit 5; }\n"
                        + "rm -rf \"$R.old\"; [ -d \"$R\" ] && mv \"$R\" \"$R.old\"\n"
                        + "mv \"$S/rootfs-ubuntu\" \"$R\" || { echo '落位失败'; exit 6; }\n"
                        + "rm -rf \"$S\" \"$R.old\"\n"
                        + "mkdir -p \"$R/tmp\" \"$R/run\" \"$R/var/log\" \"$R/opt/jjtools\" \"$R/etc/profile.d\"\n"
                        + "chmod 1777 \"$R/tmp\"\n"
                        + "printf 'nameserver 223.5.5.5\\nnameserver 8.8.8.8\\n' > \"$R/etc/resolv.conf\"\n"
                        + "cp '" + py.getAbsolutePath() + "' \"$R/opt/jjtools/server.py\"\n"
                        + "mkdir -p \"$R/opt/jjtools/tools\"\n"
                        + "cp '" + plugDir.getAbsolutePath() + "'/*.py \"$R/opt/jjtools/tools/\" 2>/dev/null\n"
                        + "chmod 644 \"$R/opt/jjtools/tools/\"*.py 2>/dev/null\n"
                        + "[ -f \"$R/opt/jjtools/config.json\" ] || cp '" + cfg.getAbsolutePath() + "' \"$R/opt/jjtools/config.json\"\n"
                        + "chmod 755 \"$R/opt/jjtools/server.py\"\n"
                        + "printf '%s' '" + toolToken(ctx) + "' > \"$R/opt/jjtools/token\"\n"
                        + "chmod 600 \"$R/opt/jjtools/token\"\n"
                        + "grep -q 'A方案 PATH 修复' \"$R/etc/profile\" 2>/dev/null || sed -i '1i # A方案 PATH 修复\\nexport PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin' \"$R/etc/profile\"\n"
                        + "printf 'export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\\n' > \"$R/etc/profile.d/00-path.sh\"\n"
                        + "echo PROVISION_OK\n";
        String out = exec(script, 900_000L, sink);
        if (out.contains("PROVISION_OK") || out.contains("已存在完整 rootfs")) {
            if (SkillRunner.rootfs(ctx).isEmpty()) SkillRunner.setRootfs(ctx, ROOTFS);
            configureLocalToolboxUrl(ctx);
        }
        return out + "\n\n部署完成。注意：这套 minbase 底包没有 python3；下次「启动」时 linux-up.sh 会自动配置 apt 镜像链（清华→阿里→中科大→官方）并自动安装 python3、ca-certificates，全程需要联网，首次大约几十秒。";
    }

    // ------------------------------------------------------------------ 挂载 / 停止

    static String mountAndStart(Context ctx, Sink sink) {
        if (ctx != null && probe().rootfs) configureLocalToolboxUrl(ctx);
        return runScript(ctx, ASSET_UP, "linux-up.sh", 300_000L, sink);
    }

    static String stop(Context ctx, Sink sink) {
        return runScript(ctx, ASSET_DOWN, "linux-down.sh", 180_000L, sink);
    }

    /** The selected backend is the built-in local toolbox. */
    private static void configureLocalToolboxUrl(Context ctx) {
        if (ctx == null) return;
        SharedPreferences p = ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        p.edit()
                .putBoolean(RemoteTools.PREF_ON, true)
                .putString(RemoteTools.PREF_URL, "http://127.0.0.1:38977")
                .putString(RemoteTools.PREF_TOKEN, toolToken(ctx))
                .apply();
    }

    private static String runScript(Context ctx, String asset, String name, long timeout, Sink sink) {
        File sh = new File(ctx.getCacheDir(), name);
        try {
            copyAsset(ctx, asset, sh, null);
        } catch (Exception e) {
            return "脚本释放失败：" + e.getClass().getSimpleName();
        }
        String p = sh.getAbsolutePath();
        return exec("cp '" + p + "' /data/local/tmp/" + name
                + " && chmod 755 /data/local/tmp/" + name
                + " && sh /data/local/tmp/" + name, timeout, sink);
    }

    /** 修复工具箱：重新释放 server.py 与配置，并重启服务。 */
    static String repairToolbox(Context ctx, Sink sink) {
        File py = new File(ctx.getCacheDir(), ASSET_PY);
        File cfg = new File(ctx.getCacheDir(), ASSET_PY_CFG);
        File plugDir = new File(ctx.getCacheDir(), "jjtools-tools");
        try {
            copyAsset(ctx, ASSET_PY, py, null);
            copyAsset(ctx, ASSET_PY_CFG, cfg, null);
            copyAssetDir(ctx, "jjtools-tools", plugDir);
        } catch (Exception e) {
            return "工具箱文件释放失败：" + e.getClass().getSimpleName();
        }
        String script =
                "R=" + ROOTFS + "\n"
                        + "[ -d \"$R/usr/bin\" ] || { echo '还没部署 Ubuntu'; exit 1; }\n"
                        + "mkdir -p \"$R/opt/jjtools/tools\" \"$R/run\"\n"
                        + "cp '" + py.getAbsolutePath() + "' \"$R/opt/jjtools/server.py\"\n"
                        + "cp '" + plugDir.getAbsolutePath() + "'/*.py \"$R/opt/jjtools/tools/\" 2>/dev/null\n"
                        + "chmod 644 \"$R/opt/jjtools/tools/\"*.py 2>/dev/null\n"
                        + "[ -f \"$R/opt/jjtools/config.json\" ] || cp '" + cfg.getAbsolutePath() + "' \"$R/opt/jjtools/config.json\"\n"
                        + "chmod 755 \"$R/opt/jjtools/server.py\"\n"
                        + "printf '%s' '" + toolToken(ctx) + "' > \"$R/opt/jjtools/token\"\n"
                        + "chmod 600 \"$R/opt/jjtools/token\"\n"
                        + BUSYBOX_LOOKUP
                        + "P=$(cat \"$R/run/jjtools.pid\" 2>/dev/null)\n"
                        + "if [ -n \"$P\" ] && $BB grep -q server.py \"/proc/$P/cmdline\" 2>/dev/null; then kill -9 \"$P\" 2>/dev/null; fi\n"
                        + "rm -f \"$R/run/jjtools.pid\"\n"
                        + "sleep 1\n"
                        + "\"$BB\" chroot \"$R\" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/root /bin/sh -c 'mkdir -p /var/log /run; cd /opt/jjtools && nohup python3 server.py >>/var/log/jjtools.err 2>&1 & echo $! > /run/jjtools.pid'\n"
                        + "sleep 3\n"
                        + "if \"$BB\" nc -z 127.0.0.1 38977 >/dev/null 2>&1; then echo '工具箱已重启 (:38977)'; "
                        + "else echo '工具箱没起来，检查 python3 是否已装'; fi\n";
        return exec(script, 120_000L, sink);
    }

    // ------------------------------------------------------------------ 维护

    static String cleanCache() {
        return exec("R=" + ROOTFS + "; "
                + "rm -rf \"$R\"/var/cache/apt/archives/*.deb \"$R\"/var/lib/apt/lists/* 2>/dev/null; "
                + BUSYBOX_LOOKUP
                + "if [ -n \"$BB\" ]; then "
                + "echo -n '清理后系统占用：'; "
                + "\"$BB\" du -shc \"$R/usr\" \"$R/etc\" \"$R/var\" \"$R/opt\" \"$R/root\" 2>/dev/null "
                + "| tail -1 | awk '{print $1}'; "
                + "else echo '已清理'; fi",
                180_000L, null);
    }

    // ------------------------------------------------------------------ 基础

    private static void copyAsset(Context ctx, String name, File dst, Sink sink) throws Exception {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = ctx.getAssets().open(name);
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            if (sink != null) sink.line("已释放 " + name + "（" + (total / 1024 / 1024) + " MB）");
        } finally {
            if (out != null) try { out.close(); } catch (Exception ignored) {}
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    // Magisk/KernelSU 的 su 默认给每条命令一个私有 mount namespace，
    // 那样挂载只有当前这条命令看得见（chroot 能用，但退出即失效、别处也看不到）。
    // 所以统一用 --mount-master 跑在 init 的全局 namespace 里；不支持的 su 自动回退。
    private static volatile boolean mountMaster = true;
    private static volatile boolean mountMasterChecked = false;

    private static boolean useMountMaster() {
        if (!mountMasterChecked) {
            synchronized (LinuxRuntime.class) {
                if (!mountMasterChecked) {
                    try {
                        Process p = Runtime.getRuntime().exec(
                                new String[]{"su", "--mount-master", "-c", "true"});
                        int code = p.waitFor();
                        mountMaster = (code == 0);
                    } catch (Exception e) {
                        mountMaster = false;
                    }
                    mountMasterChecked = true;
                    Log.i(TAG, "linux_mount_master=" + mountMaster);
                }
            }
        }
        return mountMaster;
    }

    /** 把 assets 里的目录整体释放到本地（插件目录用）。 */
    private static void copyAssetDir(Context ctx, String assetDir, File dstDir) throws Exception {
        String[] names = ctx.getAssets().list(assetDir);
        if (names == null || names.length == 0) return;
        if (!dstDir.isDirectory() && !dstDir.mkdirs()) {
            throw new Exception("mkdir failed");
        }
        for (String n : names) {
            copyAsset(ctx, assetDir + "/" + n, new File(dstDir, n), null);
        }
    }

    static String exec(String script, long timeoutMs, Sink sink) {
        Process p = null;
        StringBuilder sb = new StringBuilder();
        try {
            if (useMountMaster()) {
                p = Runtime.getRuntime().exec(new String[]{"su", "--mount-master", "-c", script});
            } else {
                p = Runtime.getRuntime().exec(new String[]{"su", "-c", script});
            }
            Thread t1 = pump(p.getInputStream(), sb, sink);
            Thread t2 = pump(p.getErrorStream(), sb, sink);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                try {
                    p.exitValue();
                    break;
                } catch (IllegalThreadStateException still) {
                    try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
                }
            }
            try {
                p.exitValue();
            } catch (IllegalThreadStateException stillRunning) {
                p.destroy();
                append(sb, "[超时 " + (timeoutMs / 1000) + "s，已终止]");
            }
            t1.join(1500);
            t2.join(1500);
        } catch (Exception e) {
            Log.w(TAG, "linux_exec_fail " + e.getClass().getSimpleName());
            return "执行失败：" + e.getClass().getSimpleName() + "（需要 root 授权）";
        } finally {
            if (p != null) try { p.destroy(); } catch (Exception ignored) {}
        }
        return sb.toString().trim();
    }

    private static void append(StringBuilder sb, String line) {
        synchronized (sb) {
            sb.append(line).append('\n');
        }
    }

    private static Thread pump(InputStream in, StringBuilder sb, Sink sink) {
        Thread t = new Thread(() -> {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
                String line;
                while ((line = r.readLine()) != null) {
                    append(sb, line);
                    if (sink != null) {
                        try { sink.line(line); } catch (RuntimeException ignored) {}
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Exception ignored) {}
            }
        }, "linux-exec");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
