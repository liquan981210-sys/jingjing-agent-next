package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;

/**
 * 桥握手密钥的读取、生成与保存。
 *
 * 密钥落在模块私有目录 {@code files/bridge.token}，权限收成只有自己可读写；
 * 微信进程那边由 root 下发一份同名副本。两份必须一致，任一份缺失即拒绝连接。
 */
final class BridgeToken {
    /** 日志标签，与桥保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    /** 桥密钥的文件名；外部大脑通道复用这个类时换成自己的文件名。 */
    private static final String DEFAULT_FILE_NAME = "bridge.token";
    /** 密钥字节数：32 字节即 64 位十六进制字符。 */
    private static final int BYTES = 32;
    /** 密钥随机源。 */
    private final SecureRandom random = new SecureRandom();
    /** 应用上下文，用于定位私有目录。 */
    private final Context context;
    /** 本实例使用的密钥文件名。 */
    private final String fileName;
    /** 当前生效的密钥；空串表示不可用，桥拒绝一切连接。 */
    private volatile String value = "";

    /** 绑定应用上下文，使用桥默认密钥文件。 */
    BridgeToken(Context context /* 应用上下文 */) {
        this(context, DEFAULT_FILE_NAME);
    }

    /** 绑定应用上下文并指定密钥文件名。 */
    BridgeToken(Context context /* 应用上下文 */, String fileName /* 密钥文件名 */) {
        this.context = context;
        this.fileName = fileName;
    }

    /** 当前密钥明文；空串表示未就绪。 */
    String value() {
        return value;
    }

    /** 是否已经有可用密钥。 */
    boolean ready() {
        return !value.isEmpty();
    }

    /** 从磁盘读取；没有或长度不足时生成一份新的并落盘。 */
    void load() {
        File file = new File(context.getFilesDir(), fileName);
        try {
            String existing = readText(file);
            if (existing.length() >= BYTES * 2) {
                value = existing;
                Log.i(TAG, "token_loaded len=" + existing.length());
                return;
            }
            String fresh = randomHex(BYTES);
            writeOwnerOnly(file, fresh);
            value = fresh;
            Log.i(TAG, "token_created len=" + fresh.length()
                    + " · 需下发到微信侧（设置页一键同步或 tools/provision-token.sh）");
        } catch (Throwable e) {
            value = "";
            Log.w(TAG, "token_unavailable " + e.getClass().getSimpleName() + " · 桥拒绝所有连接");
        }
    }

    /** 常数时间比较，避免按字符提前返回泄露前缀。 */
    static boolean equals(String expected /* 期望密钥 */, String given /* 对端上报密钥 */) {
        if (expected == null || given == null) return false;
        int n = Math.max(expected.length(), given.length()); // 以较长者决定循环次数
        int diff = expected.length() ^ given.length();        // 长度差直接并入结果
        for (int i = 0; i < n; i++) {
            char a = i < expected.length() ? expected.charAt(i) : 0;
            char b = i < given.length() ? given.charAt(i) : 0;
            diff |= a ^ b;
        }
        return diff == 0;
    }

    /** 只读取文件前若干字节，密钥本身就是定长十六进制。 */
    private static String readText(File file /* 密钥文件 */) throws IOException {
        if (!file.isFile()) return "";
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, "UTF-8").trim();
        } finally {
            try { in.close(); } catch (IOException ignored) {}
        }
    }

    /** 写入并收紧权限：仅属主可读写，杜绝同机其它应用读取。 */
    private static void writeOwnerOnly(File file /* 目标文件 */, String text /* 密钥明文 */) throws IOException {
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no files dir");
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        } finally {
            try { out.close(); } catch (IOException ignored) {}
        }
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    /** 生成指定字节数的十六进制密钥。 */
    private String randomHex(int bytes /* 字节数 */) {
        byte[] raw = new byte[bytes];
        random.nextBytes(raw);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}