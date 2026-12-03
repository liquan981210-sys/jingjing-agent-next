package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 表情原图与缩略图的落盘存放：目录命名、写入、读取、删除、扩展名嗅探。
 *
 * 从 {@link EmojiLibrary} 拆出来是因为这一块只跟文件系统打交道：
 * 按账号隔离目录、按 md5 命名、控制总大小，不涉及数据库表与标签。
 */
final class EmojiFileStore {
    /** 日志标签，与表情库保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    static final String[] SRC_EXTS = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".img"};
    /** 原图目录名，位于私有 files 下。 */
    private static final String DIR_SRC = "emoji_src";

    /** 账号 → 目录名。主库缩略图、原图、MainActivity 的 /emoji/thumb/ 都依赖它，故包内可见。 */
    static String safeDir(String account) {
        String a = account == null ? "" : account;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length() && sb.length() < 40; i++) {
            char c = a.charAt(i);
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' ? c : '_');
        }
        return sb.length() == 0 ? "_unknown_" : sb.toString();
    }

    /** files/emoji_src/<account>/ ，按账号隔离；目录不可建时返回 null。 */
    static File srcDir(Context ctx, String account) {
        File dir = new File(new File(ctx.getFilesDir(), DIR_SRC),
                safeDir(EmojiLibrary.normalizeAccount(account)));
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        return dir;
    }

    /**
     * files/emoji_src/<account>/<md5>.<ext>
     * md5 必须是 32 位小写 hex，扩展名只允许白名单，杜绝路径穿越。
     */
    static File srcFile(Context ctx, String account, String md5) {
        if (!EmojiLibrary.validMd5(md5)) return null;
        File dir = srcDir(ctx, account);
        if (dir == null) return null;
        String key = key(md5);
        for (String ext : SRC_EXTS) {
            File f = new File(dir, key + ext);
            if (f.isFile() && f.length() > 0) return f;
        }
        return new File(dir, key + ".img");
    }

    /** 原图是否已落盘（发送兜底时先看这个，避免读不存在的文件）。 */
    static boolean hasOriginal(Context ctx, String account, String md5) {
        File f = srcFile(ctx, account, md5);
        return f != null && f.isFile() && f.length() > 0;
    }

    /**
     * 落盘原图：扩展名按文件头嗅探，不信任 SAF 的 MIME。
     * @return 落盘文件；失败返回 null
     */
    static File saveOriginal(Context ctx, String account, String md5, byte[] raw) {
        if (!EmojiLibrary.validMd5(md5) || raw == null || raw.length == 0 || raw.length > EmojiLibrary.MAX_SRC_BYTES) return null;
        File dir = srcDir(ctx, account);
        if (dir == null) return null;
        String key = key(md5);
        String ext = sniffExt(raw);
        File out = new File(dir, key + ext);
        // 同一 md5 换了扩展名时，先把旧文件清掉，避免 srcFile 命中旧图
        for (String other : SRC_EXTS) {
            if (other.equals(ext)) continue;
            File stale = new File(dir, key + other);
            if (stale.isFile()) stale.delete();
        }
        try {
            FileOutputStream fos = new FileOutputStream(out, false);
            try {
                fos.write(raw);
                fos.flush();
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
            }
            return out.isFile() && out.length() > 0 ? out : null;
        } catch (Throwable t) {
            Log.w(TAG, "emoji_src_save_fail " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 读原图字节（发送兜底用）；超上限或不合法返回 null。 */
    static byte[] readOriginal(Context ctx, String account, String md5, int maxBytes) {
        File f = srcFile(ctx, account, md5);
        if (f == null || !f.isFile()) return null;
        return readFileBytes(f.getAbsolutePath(), maxBytes > 0 ? maxBytes : EmojiLibrary.MAX_SRC_BYTES);
    }

    /** 删除原图（取消收藏时调用，绝不碰微信目录）。 */
    static int deleteOriginal(Context ctx, String account, String md5) {
        if (!EmojiLibrary.validMd5(md5)) return 0;
        File dir = srcDir(ctx, account);
        if (dir == null) return 0;
        String key = key(md5);
        int n = 0;
        for (String ext : SRC_EXTS) {
            File f = new File(dir, key + ext);
            if (f.isFile() && f.delete()) n++;
        }
        return n;
    }

    static String sniffExt(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8) return ".jpg";
        if (b.length >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return ".png";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return ".gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return ".webp";
        if (b.length >= 2 && b[0] == 'B' && b[1] == 'M') return ".bmp";
        return ".img";
    }

    /** 内容 md5（32 位小写 hex）。 */
    static String md5Of(byte[] raw) {
        if (raw == null || raw.length == 0) return "";
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("MD5");
            byte[] sum = d.digest(raw);
            StringBuilder sb = new StringBuilder(32);
            for (byte x : sum) {
                sb.append(Character.forDigit((x >> 4) & 0xf, 16));
                sb.append(Character.forDigit(x & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 读文件字节，超过上限直接返回 null（打标只传缩略图，用不着大图）。 */
    static byte[] readFileBytes(String path, int maxBytes) {
        if (path == null || path.isEmpty()) return null;
        try {
            File f = new File(path);
            if (!f.isFile() || f.length() <= 0 || f.length() > maxBytes) return null;
            byte[] raw = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int off = 0;
                while (off < raw.length) {
                    int n = in.read(raw, off, raw.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            return raw;
        } catch (Throwable t) {
            return null;
        }
    }


    static String key(String md5) {
        return md5.trim().toLowerCase(Locale.ROOT);
    }

}
