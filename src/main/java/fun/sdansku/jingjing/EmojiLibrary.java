package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 表情包库：索引（不复制原图）、专辑、标签与打标状态。
 *
 * 关键约束（对应验收标准，别在这里图省事）：
 *  - **按账号隔离**：所有表和查询都带 account，切号不会串标签、串缩略图
 *  - md5 是唯一键（同账号内），严格校验 32 位小写 hex，不接受路径片段
 *  - 原图不复制，只记元数据；缩略图写 files/emoji_thumbs/<account>/，可回收且不影响原图
 *  - 人工改过标签的记录 manual=1，自动打标**不会**覆盖（SQL 层带 manual=0）
 *  - 打标状态落库，重启后可继续；失败可重试
 *  - 删除专辑只删关联；删除收藏只删索引，都不动微信原图
 */
final class EmojiLibrary extends SQLiteOpenHelper {

    private static final String TAG = BridgeServer.TAG;
    private static final String DIR_THUMB = "emoji_thumbs";
    /** 手动导入的原图（微信收藏原图是加密的，只有用户自己选的文件才落盘）。 */
    private static final int THUMB_MAX_EDGE = 128;
    /** 单张原图上限：与 MediaLibrary 的 SAF 读取上限保持一致。 */
    static final int MAX_SRC_BYTES = 12 * 1024 * 1024;
    private static final Pattern MD5_RE = Pattern.compile("^[0-9a-f]{32}$");

    static final String SOURCE_FAVORITE = "favorite";
    static final String SOURCE_CHAT = "chat";
    static final String SOURCE_MANUAL = "manual";

    static final String STATUS_PENDING = "pending";
    static final String STATUS_TAGGED = "tagged";
    static final String STATUS_FAILED = "failed";

    /** 专辑管理组件。 */
    private final EmojiAlbums albums_;
    /** 索引与缩略图组件。 */
    private final EmojiIndex index_;

    static final class Item {
        final String md5;
        final String name;
        final String source;
        final String thumb;
        final String tags;
        final String desc;
        final String status;
        final boolean manual;
        final int bytes;
        final long added;
        final String lastError;

        Item(String md5, String name, String source, String thumb, String tags, String desc,
             String status, boolean manual, int bytes, long added, String lastError) {
            this.md5 = md5;
            this.name = name;
            this.source = source;
            this.thumb = thumb;
            this.tags = tags;
            this.desc = desc;
            this.status = status;
            this.manual = manual;
            this.bytes = bytes;
            this.added = added;
            this.lastError = lastError;
        }

        /** 缩略图文件是否真的还在（清过缓存后要能补图）。 */
        boolean imageReady() {
            return thumb != null && !thumb.isEmpty() && new File(thumb).isFile();
        }

        JSONObject toJson() {
            try {
                return new JSONObject()
                        .put("md5", md5)
                        .put("name", name)
                        .put("source", source)
                        .put("tags", tags)
                        .put("desc", desc)
                        .put("status", status)
                        .put("manual", manual)
                        .put("bytes", bytes)
                        .put("added", added)
                        .put("error", lastError)
                        .put("hasImage", imageReady());
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    /** 当前库所属账号，拆出去的专辑组件要读它。 */
    final String account;

    EmojiLibrary(Context context, String account) {
        super(context.getApplicationContext(), EmojiSchema.DB_NAME, null, EmojiSchema.DB_VERSION);
        this.account = normalizeAccount(account);
        this.albums_ = new EmojiAlbums(this);
        this.index_ = new EmojiIndex(this);
    }

    /** 账号缺失时用占位符而不是空串，避免出现“空账号共享库”。 */
    /** 供拆出去的组件取可写库句柄。 */
    android.database.sqlite.SQLiteDatabase db() { return getWritableDatabase(); }

    static String normalizeAccount(String account) {
        String a = account == null ? "" : account.trim();
        if (a.isEmpty()) return "_unknown_";
        return a.length() > 120 ? a.substring(0, 120) : a;
    }

    static boolean validMd5(String md5) {
        return md5 != null && MD5_RE.matcher(md5.trim().toLowerCase(Locale.ROOT)).matches();
    }

    @Override public void onCreate(SQLiteDatabase db /* 新库 */) { EmojiSchema.create(db); }

    @Override public void onUpgrade(SQLiteDatabase db /* 旧库 */, int oldVersion /* 旧版本 */, int newVersion /* 新版本 */) {
        EmojiSchema.upgrade(db, oldVersion, newVersion);
    }

    // ---------------------------------------------------------------- 索引

    // ------------------------------------------------------------ 手动导入原图


    // ---------------------------------------------------------------- 查询

    static final String FILTER_ALL = "all";
    static final String FILTER_UNTAGGED = "untagged";
    static final String FILTER_TAGGED = "tagged";
    static final String FILTER_PENDING = "pending";
    static final String FILTER_FAILED = "failed";

    List<Item> list(String filter, String query, int offset, int limit) {
        Object[] built = buildWhere(filter, query);
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + COLUMNS + " FROM emoji WHERE " + built[0]
                        + " ORDER BY (CASE WHEN thumb<>'' THEN 0 ELSE 1 END), added DESC LIMIT ? OFFSET ?",
                EmojiUtil.concat((String[]) built[1], String.valueOf(EmojiUtil.clampInt(limit, 1, 100)),
                        String.valueOf(Math.max(0, offset))));
        List<Item> out = new ArrayList<>();
        try {
            while (c.moveToNext()) out.add(EmojiUtil.read(c));
        } finally {
            c.close();
        }
        return out;
    }

    int count(String filter, String query) {
        Object[] built = buildWhere(filter, query);
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM emoji WHERE " + built[0], (String[]) built[1]);
        try { return c.moveToFirst() ? c.getInt(0) : 0; } finally { c.close(); }
    }

    /** @return {whereSql, String[] args} */
    private Object[] buildWhere(String filter, String query) {
        StringBuilder where = new StringBuilder("account=?");
        List<String> args = new ArrayList<>();
        args.add(account);
        if (FILTER_TAGGED.equals(filter)) {
            where.append(" AND status='").append(STATUS_TAGGED).append("' AND descr<>''");
        } else if (FILTER_UNTAGGED.equals(filter)) {
            where.append(" AND (descr='' OR descr IS NULL)");
        } else if (FILTER_PENDING.equals(filter)) {
            where.append(" AND status='").append(STATUS_PENDING).append("' AND descr=''");
        } else if (FILTER_FAILED.equals(filter)) {
            where.append(" AND status='").append(STATUS_FAILED).append("'");
        }
        if (query != null && !query.trim().isEmpty()) {
            where.append(" AND (tags LIKE ? OR descr LIKE ? OR md5 LIKE ? OR name LIKE ?)");
            String like = "%" + query.trim() + "%";
            for (int i = 0; i < 4; i++) args.add(like);
        }
        return new Object[]{where.toString(), args.toArray(new String[0])};
    }

    JSONObject stats() {
        JSONObject o = new JSONObject();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery("SELECT COUNT(*),"
                    + " SUM(CASE WHEN status='" + STATUS_TAGGED + "' THEN 1 ELSE 0 END),"
                    + " SUM(CASE WHEN status='" + STATUS_PENDING + "' THEN 1 ELSE 0 END),"
                    + " SUM(CASE WHEN status='" + STATUS_FAILED + "' THEN 1 ELSE 0 END),"
                    + " SUM(CASE WHEN descr='' OR descr IS NULL THEN 1 ELSE 0 END)"
                    + " FROM emoji WHERE account=?", new String[]{account});
            if (c.moveToFirst()) {
                o.put("total", c.getInt(0));
                o.put("tagged", c.getInt(1));
                o.put("pending", c.getInt(2));
                o.put("failed", c.getInt(3));
                o.put("untagged", c.getInt(4));
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
        return o;
    }

    Item get(String md5) {
        if (!validMd5(md5)) return null;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + COLUMNS + " FROM emoji WHERE md5=? AND account=?",
                new String[]{EmojiFileStore.key(md5), account});
        try { return c.moveToFirst() ? EmojiUtil.read(c) : null; } finally { c.close(); }
    }

    boolean exists(String md5) {
        if (!validMd5(md5)) return false;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM emoji WHERE md5=? AND account=?", new String[]{EmojiFileStore.key(md5), account});
        try { return c.moveToFirst(); } finally { c.close(); }
    }

    /** 待打标批次：只取**有图**、**未人工改过**的条目。 */
    List<Item> pendingBatch(int limit, boolean includeFailed) {
        String status = includeFailed
                ? "(status='" + STATUS_PENDING + "' OR status='" + STATUS_FAILED + "')"
                : "status='" + STATUS_PENDING + "'";
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + COLUMNS + " FROM emoji WHERE account=? AND " + status
                        + " AND manual=0 AND thumb<>'' ORDER BY updated ASC LIMIT ?",
                new String[]{account, String.valueOf(EmojiUtil.clampInt(limit, 1, 50))});
        List<Item> out = new ArrayList<>();
        try {
            while (c.moveToNext()) {
                Item it = EmojiUtil.read(c);
                if (it.imageReady()) out.add(it);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /**
     * 可用于发送的 md5：**不要求有缩略图**（发送只看 md5）。
     * 排除 manual（手动导入图微信收藏里没有，Fj 按 md5 发必败）；
     * 有标签的排前面，让模型至少能从标签猜出表情大意。
     */
    List<String> md5sForSend(int limit) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT md5 FROM emoji WHERE account=? AND source<>'" + SOURCE_MANUAL + "'"
                        + " ORDER BY (CASE WHEN tags<>'' OR descr<>'' THEN 0 ELSE 1 END), added DESC"
                        + " LIMIT ?",
                new String[]{account, String.valueOf(EmojiUtil.clampInt(limit, 1, 100))});
        List<String> out = new ArrayList<>();
        try {
            while (c.moveToNext()) out.add(c.getString(0));
        } finally {
            c.close();
        }
        return out;
    }

    /** 给 guidance 用的「md5=标签」摘要；没标签的只给 md5。 */
    String tagsFor(String md5) {
        Item it = get(md5);
        if (it == null) return "";
        if (it.tags != null && !it.tags.isEmpty()) return it.tags;
        return it.desc == null ? "" : it.desc;
    }

    /** 有缩略图、可用于发送的 md5 列表（按最近添加；只读）。 */
    List<String> md5sWithImage(int limit) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT md5,thumb FROM emoji WHERE account=? AND thumb<>''"
                        + " ORDER BY added DESC LIMIT ?",
                new String[]{account, String.valueOf(EmojiUtil.clampInt(limit, 1, 100))});
        List<String> out = new ArrayList<>();
        try {
            while (c.moveToNext()) {
                String md5 = c.getString(0);
                String thumb = c.getString(1);
                if (thumb != null && !thumb.isEmpty() && new File(thumb).isFile()) out.add(md5);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /**
     * 有缩略图且有标签或描述的表情，供 EmojiSemantic 按语境挑。
     * 没打过标的条目不会出现 —— 语义挑选只建立在「看得懂」的图上。
     */
    List<Item> taggedWithImage(int limit) {
        List<Item> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + COLUMNS + " FROM emoji WHERE account=? AND thumb<>''"
                        + " AND (tags<>'' OR descr<>'') ORDER BY added DESC LIMIT ?",
                new String[]{account, String.valueOf(EmojiUtil.clampInt(limit, 1, 200))});
        try {
            while (c.moveToNext()) {
                Item it = EmojiUtil.read(c);
                if (it != null && it.imageReady()) out.add(it);
            }
        } finally {
            c.close();
        }
        return out;
    }

    // ---------------------------------------------------------------- 写入

    /** 人工编辑：manual=1，自动打标从此不再覆盖。 */
    boolean updateTags(String md5, String tags, String desc) {
        if (!validMd5(md5)) return false;
        ContentValues v = new ContentValues(5);
        v.put("tags", EmojiUtil.cap(tags == null ? "" : tags.trim(), 300));
        v.put("descr", EmojiUtil.cap(desc == null ? "" : desc.trim(), 300));
        v.put("manual", 1);
        v.put("status", STATUS_TAGGED);
        v.put("updated", System.currentTimeMillis());
        return getWritableDatabase().update("emoji", v, "md5=? AND account=?",
                new String[]{EmojiFileStore.key(md5), account}) > 0;
    }

    /**
     * 自动打标写回：**带 manual=0 条件**。
     * 万一用户在任务途中手工改过，这里会更新 0 行，人工标签得以保留。
     * @return 是否真的写进去了
     */
    boolean markTagged(String md5, String tags, String desc) {
        if (!validMd5(md5)) return false;
        ContentValues v = new ContentValues(5);
        v.put("tags", EmojiUtil.cap(tags == null ? "" : tags.trim(), 300));
        v.put("descr", EmojiUtil.cap(desc == null ? "" : desc.trim(), 300));
        v.put("status", STATUS_TAGGED);
        v.put("updated", System.currentTimeMillis());
        v.put("last_error", "");
        return getWritableDatabase().update("emoji", v,
                "md5=? AND account=? AND manual=0", new String[]{EmojiFileStore.key(md5), account}) > 0;
    }

    boolean markFailed(String md5, String error) {
        if (!validMd5(md5)) return false;
        SQLiteDatabase db = getWritableDatabase();
        android.database.sqlite.SQLiteStatement st = db.compileStatement(
                "UPDATE emoji SET status='" + STATUS_FAILED
                        + "', last_error=?, updated=?, tries=tries+1"
                        + " WHERE md5=? AND account=? AND manual=0");
        try {
            st.bindString(1, EmojiUtil.cap(error == null ? "" : error, 200));
            st.bindLong(2, System.currentTimeMillis());
            st.bindString(3, EmojiFileStore.key(md5));
            st.bindString(4, account);
            return st.executeUpdateDelete() > 0;
        } finally {
            try { st.close(); } catch (Exception ignored) {}
        }
    }

    boolean markPending(String md5) {
        if (!validMd5(md5)) return false;
        ContentValues v = new ContentValues(3);
        v.put("status", STATUS_PENDING);
        v.put("updated", System.currentTimeMillis());
        v.put("last_error", "");
        return getWritableDatabase().update("emoji", v, "md5=? AND account=?",
                new String[]{EmojiFileStore.key(md5), account}) > 0;
    }

    /** 清理以前同步进来的系统内置表情和全局 key 行（catalog 17/49/50/153），避免占着待打标名额。 */
    int pruneSystemCatalogs() {
        try {
            return getWritableDatabase().delete("emoji",
                    "account=? AND source=? AND catalog IN (17,49,50,153)",
                    new String[]{account, SOURCE_FAVORITE});
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** 图读不出来（加密/未下载/解码失败）——状态不算失败，单独记原因。 */
    void markImageUnavailable(String md5, String reason) {
        if (!validMd5(md5)) return;
        ContentValues v = new ContentValues(2);
        v.put("last_error", "no_image:" + EmojiUtil.cap(reason == null ? "" : reason, 60));
        v.put("updated", System.currentTimeMillis());
        getWritableDatabase().update("emoji", v, "md5=? AND account=?",
                new String[]{EmojiFileStore.key(md5), account});
    }

    /** 重启恢复：把上次没跑完的失败项重置为待处理（不碰人工条目）。 */
    int resumeUnfinished() {
        ContentValues v = new ContentValues(1);
        v.put("status", STATUS_PENDING);
        return getWritableDatabase().update("emoji", v,
                "status=? AND manual=0 AND account=?", new String[]{STATUS_FAILED, account});
    }

    /** 取消收藏：只删索引与专辑关联；手动导入的原图是我们自己的副本，一并清掉。 */
    boolean remove(String md5) {
        if (!validMd5(md5)) return false;
        String key = EmojiFileStore.key(md5);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("album_item", "md5=? AND account=?", new String[]{key, account});
            int n = db.delete("emoji", "md5=? AND account=?", new String[]{key, account});
            db.setTransactionSuccessful();
            return n > 0;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * 取消收藏 + 清本地副本（缩略图与原图）。
     * Context 是给文件操作用的；DB 层只认 account，两者必须一致。
     */
    boolean removeWithLocal(Context ctx, String md5) {
        if (!validMd5(md5)) return false;
        boolean ok = remove(md5);
        File thumb = new File(new File(new File(ctx.getFilesDir(), DIR_THUMB), EmojiFileStore.safeDir(account)),
                EmojiFileStore.key(md5) + ".png");
        if (thumb.isFile()) thumb.delete();
        EmojiFileStore.deleteOriginal(ctx, account, md5);
        return ok;
    }

    /** 同账号下按内容哈希兜底查重（避免同图不同来源重复建档）。 */
    boolean existsByContent(String contentMd5) {
        return exists(contentMd5);
    }


    // ---------------------------------------------------------------- 内部

    private static final String COLUMNS =
            "md5,name,source,thumb,tags,descr,status,manual,bytes,added,last_error";

    // ---------------------------------------------------------------- 专辑（转发到 EmojiAlbums）

    /** 专辑列表。 */
    List<EmojiAlbums.Album> albums() { return albums_.albums(); }
    /** 新建专辑，重名或空名返回 -1。 */
    long createAlbum(String name /* 专辑名 */) { return albums_.createAlbum(name); }
    /** 重命名专辑。 */
    boolean renameAlbum(long id /* 专辑标识 */, String name /* 新名字 */) { return albums_.renameAlbum(id, name); }
    /** 删除专辑及其条目。 */
    boolean deleteAlbum(long id /* 专辑标识 */) { return albums_.deleteAlbum(id); }
    /** 把表情加入专辑。 */
    boolean addToAlbum(long albumId /* 专辑标识 */, String md5 /* 素材标识 */) { return albums_.addToAlbum(albumId, md5); }
    /** 把表情移出专辑。 */
    boolean removeFromAlbum(long albumId /* 专辑标识 */, String md5 /* 素材标识 */) { return albums_.removeFromAlbum(albumId, md5); }
    /** 专辑内的表情分页。 */
    List<Item> albumItems(long albumId /* 专辑标识 */, int offset /* 起点 */, int limit /* 条数 */) {
        return albums_.albumItems(albumId, offset, limit);
    }
    /** 该表情属于哪些专辑。 */
    List<Long> albumIdsOf(String md5 /* 素材标识 */) { return albums_.albumIdsOf(md5); }


    // ---------------------------------------------------------------- 索引与缩略图（转发到 EmojiIndex）

    /** 登记表情元数据。 */
    boolean upsertMeta(String md5 /* 素材标识 */, String name /* 名字 */, String source /* 来源 */, int catalog /* 微信分类 */) {
        return index_.upsertMeta(md5, name, source, catalog);
    }
    /** 记录原图字节数。 */
    void noteOriginal(String md5 /* 素材标识 */, int bytes /* 字节数 */) { index_.noteOriginal(md5, bytes); }
    /** 生成并保存缩略图，返回路径。 */
    String saveThumbnail(Context ctx /* 应用环境 */, String md5 /* 素材标识 */, byte[] raw /* 原图字节 */) {
        return index_.saveThumbnail(ctx, md5, raw);
    }
    /** 导入一张本地图片到表情库。 */
    Item importImage(Context ctx /* 应用环境 */, byte[] raw /* 图片字节 */, String name /* 名字 */) {
        return index_.importImage(ctx, raw, name);
    }
    /** 原图占用总字节数。 */
    long originalBytes(Context ctx /* 应用环境 */) { return index_.originalBytes(ctx); }
    /** 清理缩略图缓存，返回删除数量。 */
    int clearThumbCache(Context ctx /* 应用环境 */) { return index_.clearThumbCache(ctx); }

}
