package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 从聊天里收表情（自动或手动）。
 *
 * 只在 MessagePipeline 通过「帧合法 + 白名单 + 去重」之后才会被调用，所以不会扫描未授权会话。
 * 解码/哈希/缩略图都在有界队列里跑（满了直接丢弃并记日志，不无限堆积）。
 *
 * 去重原则：**一个表情只建一条记录**。微信给的 md5 就是身份；
 * 内容哈希只用来校验/兜底，绝不为同一张图再插第二条。
 */
final class EmojiFavorites {

    private static final String TAG = BridgeServer.TAG;
    private static final int MAX_QUEUE = 16;
    /** 单张表情的 base64 上限（约 1MB 原图），超过直接放弃，避免打爆内存。 */
    private static final int MAX_B64_CHARS = 1_400_000;

    private final Context context;
    private final ThreadPoolExecutor jobs = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(MAX_QUEUE));

    EmojiFavorites(Context context) {
        this.context = context.getApplicationContext();
    }

    void shutdown() {
        jobs.shutdownNow();
    }

    void save(final String account, final String md5, final String b64, final String origin,
              final boolean dedupe, final boolean manual) {
        if (!EmojiLibrary.validMd5(md5)) return;
        if (b64 != null && b64.length() > MAX_B64_CHARS) {
            Log.i(TAG, "emoji_fav too_large b64=" + b64.length());
            return;
        }
        try {
            jobs.execute(() -> doSave(account, md5.trim().toLowerCase(java.util.Locale.ROOT),
                    b64, origin, dedupe, manual));
        } catch (Exception e) {
            Log.i(TAG, "emoji_fav queue_full");
        }
    }

    private void doSave(String account, String md5, String b64, String origin,
                        boolean dedupe, boolean manual) {
        EmojiLibrary lib = new EmojiLibrary(context, account);
        try {
            boolean existed = lib.exists(md5);
            if (existed && dedupe && !manual) {
                Log.i(TAG, "emoji_fav dup md5=" + md5);
                return;
            }
            if (!existed) {
                lib.upsertMeta(md5, "", EmojiLibrary.SOURCE_CHAT, 0);
            }
            if (b64 == null || b64.isEmpty()) {
                // 只有元数据：登记但标记无图，界面会提示走「从聊天收藏」重试
                lib.markImageUnavailable(md5, "no_image_in_frame");
                return;
            }
            EmojiLibrary.Item current = lib.get(md5);
            if (current != null && current.imageReady() && dedupe && !manual) {
                Log.i(TAG, "emoji_fav has_image md5=" + md5);
                return;
            }
            byte[] raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
            lib.noteOriginal(md5, raw.length);
            String thumb = lib.saveThumbnail(context, md5, raw);
            String contentHash = EmojiFavorites.md5Hex(raw);
            Log.i(TAG, "emoji_fav saved md5=" + md5 + " origin=" + origin
                    + " bytes=" + raw.length + " hashMatch=" + md5.equals(contentHash)
                    + " thumb=" + (!thumb.isEmpty()) + " manual=" + manual);
            if (thumb.isEmpty()) {
                lib.markImageUnavailable(md5, "decode_failed");
            }
        } catch (Throwable t) {
            Log.w(TAG, "emoji_fav fail " + t.getClass().getSimpleName());
        } finally {
            lib.close();
        }
    }

    /** 用户手动导入一张本地图片当表情（SAF 选择或相册）。 */
    void importBytes(final String account, final byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > 8 * 1024 * 1024) return;
        final String md5 = md5Hex(raw);
        if (!EmojiLibrary.validMd5(md5)) return;
        try {
            jobs.execute(() -> {
                EmojiLibrary lib = new EmojiLibrary(context, account);
                try {
                    lib.upsertMeta(md5, "", EmojiLibrary.SOURCE_MANUAL, 0);
                    lib.noteOriginal(md5, raw.length);
                    String thumb = lib.saveThumbnail(context, md5, raw);
                    if (thumb.isEmpty()) lib.markImageUnavailable(md5, "decode_failed");
                    Log.i(TAG, "emoji_import md5=" + md5 + " bytes=" + raw.length);
                } finally {
                    lib.close();
                }
            });
        } catch (Exception ignored) {}
    }

    static String md5Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
