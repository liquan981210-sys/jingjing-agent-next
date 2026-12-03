package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 表情专辑：新建、改名、删除、把表情塞进或移出专辑、按专辑分页取内容。
 *
 * 从 {@link EmojiLibrary} 拆出来是因为专辑是一套独立的表关系（album / album_item），
 * 与表情元数据、缩略图、标签互不影响。密码业务仍共用同一个数据库句柄。
 */
final class EmojiAlbums {
    /** 所属表情库，用于取数据库与当前账号。 */
    private final EmojiLibrary library;

    /** 绑定所属表情库。 */
    EmojiAlbums(EmojiLibrary library /* 所属表情库 */) {
        this.library = library;
    }

    static final class Album {
        final long id;
        final String name;
        final int count;
        final long created;
        Album(long id, String name, int count, long created) {
            this.id = id; this.name = name; this.count = count; this.created = created;
        }
        JSONObject toJson() {
            try {
                return new JSONObject().put("id", id).put("name", name)
                        .put("count", count).put("created", created);
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    List<Album> albums() {
        Cursor c = library.db().rawQuery(
                "SELECT a.id,a.name,a.created,"
                        + " (SELECT COUNT(*) FROM album_item i WHERE i.album_id=a.id)"
                        + " FROM album a WHERE a.account=? ORDER BY a.created ASC",
                new String[]{library.account});
        List<Album> out = new ArrayList<>();
        try {
            while (c.moveToNext()) out.add(new Album(c.getLong(0), c.getString(1), c.getInt(3), c.getLong(2)));
        } finally {
            c.close();
        }
        return out;
    }

    long createAlbum(String name) {
        String n = EmojiUtil.cap(name == null ? "" : name.trim(), 40);
        if (n.isEmpty()) return -1;
        ContentValues v = new ContentValues(3);
        v.put("library.account", library.account);
        v.put("name", n);
        v.put("created", System.currentTimeMillis());
        try {
            return library.db().insertOrThrow("album", null, v);
        } catch (Exception e) {
            return -1;
        }
    }

    boolean renameAlbum(long id, String name) {
        String n = EmojiUtil.cap(name == null ? "" : name.trim(), 40);
        if (n.isEmpty()) return false;
        ContentValues v = new ContentValues(1);
        v.put("name", n);
        try {
            return library.db().update("album", v, "id=? AND library.account=?",
                    new String[]{String.valueOf(id), library.account}) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 删专辑只删关联，不动 emoji、不动原图。 */
    boolean deleteAlbum(long id) {
        SQLiteDatabase db = library.db();
        db.beginTransaction();
        try {
            db.delete("album_item", "album_id=? AND library.account=?",
                    new String[]{String.valueOf(id), library.account});
            int n = db.delete("album", "id=? AND library.account=?",
                    new String[]{String.valueOf(id), library.account});
            db.setTransactionSuccessful();
            return n > 0;
        } finally {
            db.endTransaction();
        }
    }

    boolean addToAlbum(long albumId, String md5) {
        if (!EmojiLibrary.validMd5(md5)) return false;
        ContentValues v = new ContentValues(4);
        v.put("album_id", albumId);
        v.put("library.account", library.account);
        v.put("md5", EmojiFileStore.key(md5));
        v.put("added", System.currentTimeMillis());
        try {
            library.db().insertWithOnConflict("album_item", null, v,
                    SQLiteDatabase.CONFLICT_IGNORE);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    boolean removeFromAlbum(long albumId, String md5) {
        if (!EmojiLibrary.validMd5(md5)) return false;
        return library.db().delete("album_item", "album_id=? AND md5=? AND library.account=?",
                new String[]{String.valueOf(albumId), EmojiFileStore.key(md5), library.account}) > 0;
    }

    List<EmojiLibrary.Item> albumItems(long albumId, int offset, int limit) {
        Cursor c = library.db().rawQuery(
                "SELECT " + EmojiUtil.prefix("e.") + " FROM emoji e JOIN album_item i ON i.md5=e.md5"
                        + " AND i.account=e.account WHERE i.album_id=? AND i.account=?"
                        + " ORDER BY i.added DESC LIMIT ? OFFSET ?",
                new String[]{String.valueOf(albumId), library.account,
                        String.valueOf(EmojiUtil.clampInt(limit, 1, 100)), String.valueOf(Math.max(0, offset))});
        List<EmojiLibrary.Item> out = new ArrayList<>();
        try {
            while (c.moveToNext()) out.add(EmojiUtil.read(c));
        } finally {
            c.close();
        }
        return out;
    }

    List<Long> albumIdsOf(String md5) {
        List<Long> out = new ArrayList<>();
        if (!EmojiLibrary.validMd5(md5)) return out;
        Cursor c = library.db().rawQuery(
                "SELECT album_id FROM album_item WHERE md5=? AND library.account=?",
                new String[]{EmojiFileStore.key(md5), library.account});
        try {
            while (c.moveToNext()) out.add(c.getLong(0));
        } finally {
            c.close();
        }
        return out;
    }

}
