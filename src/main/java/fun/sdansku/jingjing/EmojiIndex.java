package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;
import java.security.MessageDigest;

/**
 * 表情索引维护：元数据登记、原图大小、缩略图生成、本地图片导入、缓存清理。
 *
 * 从 {@link EmojiLibrary} 拆出来是因为这几件事都围绕「往库里补一条可用记录」：
 * 拿到字节、判重、算 md5、生成缩略图、写行。与查询、专辑、文件存放各自分离。
 */
final class EmojiIndex {
    /** 日志标签，与表情库保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    /** 缩略图最长边，超过就等比缩小。 */
    private static final int THUMB_MAX_EDGE = 128;
    /** 缩略图目录名。 */
    private static final String DIR_THUMB = "emoji_thumbs";

    /** 所属表情库。 */
    private final EmojiLibrary library;

    /** 绑定所属表情库。 */
    EmojiIndex(EmojiLibrary library /* 所属表情库 */) {
        this.library = library;
    }

    /** 登记元数据；已存在只补名称，不覆盖标签、不把 tagged 打回 pending。 */
    boolean upsertMeta(String md5, String name, String source, int catalog) {
        if (!EmojiLibrary.validMd5(md5)) return false;
        String key = md5.trim().toLowerCase(Locale.ROOT);
        SQLiteDatabase db = library.db();
        Cursor c = db.rawQuery("SELECT 1 FROM emoji WHERE md5=? AND library.account=?",
                new String[]{key, library.account});
        boolean exists;
        try { exists = c.moveToFirst(); } finally { c.close(); }
        if (exists) {
            String n = name == null ? "" : name.trim();
            if (!n.isEmpty()) {
                ContentValues v = new ContentValues(2);
                v.put("name", EmojiUtil.cap(n, 80));
                v.put("updated", System.currentTimeMillis());
                db.update("emoji", v, "md5=? AND library.account=?", new String[]{key, library.account});
            }
            return false;
        }
        long now = System.currentTimeMillis();
        ContentValues v = new ContentValues();
        v.put("md5", key);
        v.put("library.account", library.account);
        v.put("name", EmojiUtil.cap(name == null ? "" : name.trim(), 80));
        v.put("source", source == null ? EmojiLibrary.SOURCE_FAVORITE : source);
        v.put("catalog", catalog);
        v.put("status", EmojiLibrary.STATUS_PENDING);
        v.put("added", now);
        v.put("updated", now);
        return db.insertWithOnConflict("emoji", null, v, SQLiteDatabase.CONFLICT_IGNORE) > 0;
    }

    void noteOriginal(String md5, int bytes) {
        if (!EmojiLibrary.validMd5(md5) || bytes <= 0) return;
        ContentValues v = new ContentValues(2);
        v.put("bytes", bytes);
        v.put("updated", System.currentTimeMillis());
        library.db().update("emoji", v, "md5=? AND library.account=?",
                new String[]{EmojiFileStore.key(md5), library.account});
    }

    /** 生成缩略图（原图不动）。返回缩略图路径，失败返回空串。 */
    String saveThumbnail(Context ctx, String md5, byte[] raw) {
        if (!EmojiLibrary.validMd5(md5) || raw == null || raw.length == 0) return "";
        String key = EmojiFileStore.key(md5);
        Bitmap bmp = null;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, probe);
            if (probe.outWidth <= 0 || probe.outHeight <= 0) return "";
            int sample = 1;
            int maxSide = Math.max(probe.outWidth, probe.outHeight);
            while (maxSide / (sample * 2) >= THUMB_MAX_EDGE) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) return "";
            int w = bmp.getWidth(), h = bmp.getHeight();
            int edge = Math.max(w, h);
            if (edge > THUMB_MAX_EDGE) {
                float scale = THUMB_MAX_EDGE / (float) edge;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            File dir = new File(new File(ctx.getFilesDir(), DIR_THUMB), EmojiFileStore.safeDir(library.account));
            if (!dir.isDirectory() && !dir.mkdirs()) return "";
            File out = new File(dir, key + ".png");
            FileOutputStream fos = new FileOutputStream(out, false);
            try {
                bmp.compress(Bitmap.CompressFormat.PNG, 90, fos);
                fos.flush();
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
            }
            ContentValues v = new ContentValues(2);
            v.put("thumb", out.getAbsolutePath());
            v.put("updated", System.currentTimeMillis());
            library.db().update("emoji", v, "md5=? AND library.account=?",
                    new String[]{key, library.account});
            return out.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "emoji_thumb_fail " + t.getClass().getSimpleName());
            return "";
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    /**
     * 手动导入一张图：算 md5 → 原图落盘 → 登记索引（source=manual）→ 生成缩略图。
     *
     * 幂等：同账号同 md5 已存在时只补缩略图/名称，不覆盖人工标签（upsertMeta 里已带该语义）。
     *
     * @return {EmojiLibrary.Item, boolean created}；raw 解码失败返回 null
     */
    EmojiLibrary.Item importImage(Context ctx, byte[] raw, String name) {
        if (raw == null || raw.length == 0 || raw.length > EmojiLibrary.MAX_SRC_BYTES) return null;
        String md5 = EmojiFileStore.md5Of(raw);
        if (!EmojiLibrary.validMd5(md5)) return null;

        // 先确认能解码，避免把垃圾文件写进 files/ 再回滚
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, probe);
        if (probe.outWidth <= 0 || probe.outHeight <= 0) return null;

        boolean existed = library.exists(md5);
        String clean = EmojiUtil.cap(name == null ? "" : name.trim(), 80);
        if (clean.isEmpty()) clean = "手动导入";

        if (!existed) {
            upsertMeta(md5, clean, EmojiLibrary.SOURCE_MANUAL, 0);
        }
        noteOriginal(md5, raw.length);
        File saved = EmojiFileStore.saveOriginal(ctx, library.account, md5, raw);
        if (saved == null) {
            if (!existed) library.remove(md5);
            return null;
        }
        saveThumbnail(ctx, md5, raw);
        EmojiLibrary.Item it = library.get(md5);
        if (it == null) return null;
        Log.i(TAG, "emoji_import md5=" + md5 + " bytes=" + raw.length
                + " new=" + (!existed) + " src=" + saved.getName());
        return it;
    }

    /** 本账号原图占用字节数（设置页展示用）。 */
    long originalBytes(Context ctx) {
        File dir = EmojiFileStore.srcDir(ctx, library.account);
        if (dir == null) return 0L;
        long total = 0L;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) if (f != null && f.isFile()) total += f.length();
        }
        return total;
    }

    /** 清掉当前账号的缩略图文件，并把 thumb 字段清空，下次能重新补图。 */
    int clearThumbCache(Context ctx) {
        File dir = new File(new File(ctx.getFilesDir(), DIR_THUMB), EmojiFileStore.safeDir(library.account));
        int n = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) if (f != null && f.isFile() && f.delete()) n++;
        }
        ContentValues v = new ContentValues(1);
        v.put("thumb", "");
        library.db().update("emoji", v, "library.account=?", new String[]{library.account});
        return n;
    }

}
