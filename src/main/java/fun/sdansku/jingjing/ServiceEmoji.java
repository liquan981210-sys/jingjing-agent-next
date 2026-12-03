package fun.sdansku.jingjing;

import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * 微信收藏表情的同步、原图取回与缩略图登记。
 *
 * 从 {@link WechatService} 拆出来是因为这三条帧链路（清单 / 探针 / 原图）自成一体：
 * 只碰表情库、只发「表情已就绪」广播，与消息收发和发送门禁无关。
 */
final class ServiceEmoji {
    /** 日志标签沿用服务日志。 */
    private static final String TAG = BridgeServer.TAG;
    /** 所属服务，用于取应用环境、账号与广播能力。 */
    private final WechatService service;
    /** 表情库读写线程，避免阻塞桥读线程。 */
    private final ExecutorService exec;

    /** 绑定服务与它的事件线程池。 */
    ServiceEmoji(WechatService service /* 所属服务 */, ExecutorService exec /* 表情库线程池 */) {
        this.service = service;
        this.exec = exec;
    }

    /** 探针结果只写日志与状态，不做数据落库。 */
    void handleProbe(JSONObject frame /* 探针回包 */) {
        try {
            service.status("表情库探测完成："
                    + (frame.optBoolean("ok", false) ? "成功" : frame.optString("err", "失败")));
        } catch (Exception e) {
            service.status("表情库探测结果写入失败");
        }
    }

    /**
     * 收到某个表情的原图字节：生成缩略图并登记。
     * 原图不复制；缩略图写入 files/emoji_thumbs/，可随时回收。
     */
    void handleBlob(JSONObject frame /* 原图回包 */) {
        // 无效条目过滤第一道：md5 不是 32 位 hex 的一律不落库，也不建缩略图
        final String md5 /* 素材标识，统一小写 */ = frame.optString("md5", "").trim().toLowerCase(Locale.ROOT);
        if (!EmojiLibrary.validMd5(md5)) {
            Log.i(TAG, "emoji_blob_skip bad_md5=" + frame.optString("md5", ""));
            return;
        }
        if (!frame.optBoolean("ok", false)) {
            final String why /* 失败原因，界面要显示 */ = frame.optString("err", "");
            Log.i(TAG, "emoji_blob_miss md5=" + md5 + " err=" + why);
            // 记下原因，界面上能说清「为什么没缩略图」，而不是一片空白
            exec.execute(() -> {
                EmojiLibrary lib = new EmojiLibrary(service, service.account());
                try {
                    if (lib.exists(md5)) lib.markImageUnavailable(md5, why);
                } finally {
                    lib.close();
                }
            });
            return;
        }
        final String b64 /* 原图字节的 base64 */ = frame.optString("b64", "");
        if (b64.isEmpty()) return;
        exec.execute(() -> {
            EmojiLibrary lib = new EmojiLibrary(service, service.account());
            try {
                byte[] raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
                // 无效条目过滤第二道：hook 侧解码失败时可能回非图片字节，直接丢，不生成假缩略图
                if (!looksLikeImage(raw)) {
                    Log.w(TAG, "emoji_blob_not_image md5=" + md5 + " bytes=" + (raw == null ? 0 : raw.length));
                    if (lib.exists(md5)) lib.markImageUnavailable(md5, "not_image");
                    return;
                }
                lib.upsertMeta(md5, "", EmojiLibrary.SOURCE_FAVORITE, 0);
                lib.noteOriginal(md5, raw.length);
                String thumb = lib.saveThumbnail(service, md5, raw);
                if (thumb.isEmpty()) {
                    Log.w(TAG, "emoji_blob_thumb_fail md5=" + md5);
                    if (lib.exists(md5)) lib.markImageUnavailable(md5, "thumb_failed");
                    return;
                }
                // 之前记的「无原图：微信本地加密」必须清掉，否则界面一直显示老原因
                EmojiLibrary.Item item = lib.get(md5);
                if (item != null && !EmojiLibrary.STATUS_TAGGED.equals(item.status)) lib.markPending(md5);
                Log.i(TAG, "emoji_blob_ok md5=" + md5 + " bytes=" + raw.length
                        + " src=" + frame.optString("src", "") + " thumb=true");
                notifyChanged();
            } catch (Throwable t) {
                Log.w(TAG, "emoji_blob_fail " + t.getClass().getSimpleName());
            } finally {
                lib.close();
            }
        });
    }

    /** 收藏表情清单：先落缓存文件，再索引入库并排队取缩略图。 */
    void handleList(JSONObject frame /* 清单回包 */) {
        boolean ok /* 回包是否成功 */ = frame.optBoolean("ok", false);
        int count /* 条目数 */ = 0;
        String err /* 失败原因 */ = frame.optString("err", "");
        if (ok) {
            try {
                JSONArray items /* 微信返回的表情条目 */ = frame.optJSONArray("items");
                count = items == null ? 0 : items.length();
                java.io.File out = new java.io.File(service.getFilesDir(), "emoji_cache.json");
                java.io.FileOutputStream fos = new java.io.FileOutputStream(out, false);
                try {
                    fos.write(frame.toString().getBytes("UTF-8"));
                    fos.flush();
                } finally {
                    try { fos.close(); } catch (Exception ignored) {}
                }
                Log.i(TAG, "emoji_sync ok count=" + count);
                importIndex(items);
            } catch (Exception e) {
                ok = false;
                err = "缓存保存失败";
            }
        } else {
            Log.w(TAG, "emoji_sync fail err=" + err);
        }
        Intent ready = new Intent(WechatService.ACTION_EMOJI_READY);
        ready.setPackage(service.getPackageName());
        ready.putExtra("ok", ok);
        ready.putExtra("count", count);
        ready.putExtra("err", err);
        service.sendBroadcast(ready);
    }

    /**
     * 把收藏表情列表索引进本地库，并为缺缩略图的条目排队取原图。
     * 只登记元数据；原图不复制，缩略图另行生成。每次最多排 50 个。
     */
    private void importIndex(final JSONArray items /* 微信表情条目 */) {
        if (items == null || items.length() == 0) return;
        exec.execute(() -> {
            EmojiLibrary lib = new EmojiLibrary(service, service.account());
            int fresh /* 新登记数 */ = 0;
            int skipped /* 跳过数 */ = 0;
            List<String> needThumb /* 待取缩略图的素材 */ = new ArrayList<>();
            try {
                int pruned /* 清理掉的系统相册条目数 */ = lib.pruneSystemCatalogs();
                HashSet<String> seen /* 本批已见 md5，用于去重 */ = new HashSet<>();
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o /* 当前条目 */ = items.optJSONObject(i);
                    if (o == null) { skipped++; continue; }
                    String md5 = o.optString("md5", "").trim().toLowerCase(Locale.ROOT);
                    // 无效条目过滤：md5 非 32 位 hex、同一批里重复的，直接跳过，不建脏行也不排队取图
                    if (!EmojiLibrary.validMd5(md5) || !seen.add(md5)) { skipped++; continue; }
                    int catalog /* 微信分类号 */ = o.optInt("catalog", 0);
                    if (catalog == 153 || catalog == 17 || catalog == 49 || catalog == 50) {
                        skipped++;
                        continue;
                    }
                    String name = o.optString("name", "").trim();
                    if (lib.upsertMeta(md5, name, EmojiLibrary.SOURCE_FAVORITE, catalog)) fresh++;
                    EmojiLibrary.Item item = lib.get(md5);
                    // 只有「缩略图字段空」或「缩略图文件已失效」的才排队取图
                    if (item != null && !item.imageReady() && needThumb.size() < 50) {
                        needThumb.add(md5);
                    }
                }
                Log.i(TAG, "emoji_index fresh=" + fresh + " pruned=" + pruned
                        + " skipped=" + skipped + " needThumb=" + needThumb.size());
                if (pruned > 0) notifyChanged();
                for (String md5 : needThumb) {
                    if (!service.bridge.requestEmojiBlob("t" + System.currentTimeMillis(), md5)) break;
                    try { Thread.sleep(120L); } catch (InterruptedException ignored) { break; }
                }
            } catch (Throwable t) {
                Log.w(TAG, "emoji_index fail " + t.getClass().getSimpleName());
            } finally {
                lib.close();
            }
        });
    }

    /** 表情库变化后通知界面刷新；服务内其他表情操作也走这里。 */
    void notifyChanged() {
        try {
            Intent ready = new Intent(WechatService.ACTION_EMOJI_READY);
            ready.setPackage(service.getPackageName());
            ready.putExtra("ok", true);
            ready.putExtra("err", "");
            service.sendBroadcast(ready);
        } catch (RuntimeException ignored) {
        }
    }

    /** PNG/JPEG/GIF/WEBP 头 + BitmapFactory 边界探测：只放真能解码的字节进缩略图。 */
    private static boolean looksLikeImage(byte[] b /* 待判断字节 */) {
        if (b == null || b.length < 8) return false;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return true;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') return true;
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return true;
        try {
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length, options);
            return options.outWidth > 0 && options.outHeight > 0;
        } catch (Throwable t) {
            return false;
        }
    }
}