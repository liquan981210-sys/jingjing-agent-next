package fun.sdansku.jingjing;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.SecureRandom;

/**
 * 桥握手 Token 下发：把模块侧 {@code files/bridge.token} 用 root 写到微信侧私有目录并收紧权限。
 *
 * 新装 / 换机后，微信侧还没有 token，桥不会被接受握手；跑一次这里就补齐。
 * Web 控制台与原生设置页共用这份实现，避免两套 su 命令各写各的。
 */
final class BridgeSync {
    /** 同步结果：是否成功 + 给用户看的提示文本。 */
    static final class Result {
        /** 是否成功写入微信侧。 */
        final boolean ok;
        /** 面向用户的结果说明。 */
        final String message;

        Result(boolean ok /* 是否成功 */, String message /* 提示文本 */) {
            this.ok = ok;
            this.message = message;
        }
    }

    /** 工具类不创建实例。 */
    private BridgeSync() {}

    /** 执行一次同步（阻塞，调用方须在后台线程）；失败返回带原因的 Result，不向上抛异常。 */
    static Result syncToWechat(Context ctx /* 应用环境 */) {
        try {
            int wxUid = ctx.getPackageManager().getApplicationInfo("com.tencent.mm", 0).uid; // 微信 UID，决定文件属主
            File local = new File(ctx.getFilesDir(), BridgeServer.TOKEN_FILE);
            String tok = readOrCreate(local); // 模块侧 token，缺失则生成
            String cmd = "mkdir -p /data/data/com.tencent.mm/files && "
                    + "chown " + wxUid + ":" + wxUid + " /data/data/com.tencent.mm/files && "
                    + "chmod 700 /data/data/com.tencent.mm/files && "
                    + "printf '%s' '" + tok + "' > /data/data/com.tencent.mm/files/jingjing.bridge.token && "
                    + "chown " + wxUid + ":" + wxUid + " /data/data/com.tencent.mm/files/jingjing.bridge.token && "
                    + "chmod 600 /data/data/com.tencent.mm/files/jingjing.bridge.token && "
                    + "(command -v restorecon >/dev/null 2>&1 && restorecon /data/data/com.tencent.mm/files/jingjing.bridge.token || true)";
            Process proc = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            int rc = proc.waitFor(); // 等 su 执行结束拿返回码
            if (rc == 0) return new Result(true, "握手 Token 已同步到微信侧（0600）");
            return new Result(false, "同步失败（rc=" + rc + "），请确认 Root 授权");
        } catch (Exception e) {
            return new Result(false, "同步失败：" + e.getClass().getSimpleName());
        }
    }

    /** 读模块侧 token；缺失或不是 64+ 位十六进制时生成一份并落盘（仅属主可读写）。 */
    private static String readOrCreate(File local /* 模块侧 token 文件 */) throws Exception {
        String tok = "";
        if (local.isFile()) {
            FileInputStream in = new FileInputStream(local);
            try {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n > 0) tok = new String(buf, 0, n, "UTF-8").trim();
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
        }
        if (tok.matches("[0-9a-fA-F]{64,}")) return tok; // 已有合规 token 直接沿用
        byte[] raw = new byte[32]; // 32 字节即 64 位十六进制
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(64);
        for (byte x : raw) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        tok = sb.toString();
        FileOutputStream out = new FileOutputStream(local, false);
        try { out.write(tok.getBytes("UTF-8")); out.flush(); } finally { try { out.close(); } catch (Exception ignored) {} }
        local.setReadable(false, false); local.setReadable(true, true);
        local.setWritable(false, false); local.setWritable(true, true);
        return tok;
    }
}
