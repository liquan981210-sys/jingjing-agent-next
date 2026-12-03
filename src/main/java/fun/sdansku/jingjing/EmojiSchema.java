package fun.sdansku.jingjing;

import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

/**
 * 表情库的三张表与升级策略。
 *
 * 从 {@link EmojiLibrary} 拆出来是因为「表结构长什么样、怎么升级」与「怎么读写表情」是两件事：
 * 前者一年动不了几次，后者天天在用，混在一起改表时更容易碰坏读写逻辑。
 *
 * v1 → v2 的做法是**重建**而不是数据迁移：v1 只在本机测试期间存在过，
 * 旧库没有账号字段，猜归属比丢数据更危险。
 */
final class EmojiSchema {
    /** 日志标签，与表情库保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    /** 表情库版本：v2 起所有行按账号隔离。 */
    static final int DB_VERSION = 2;
    /** 表情库文件名。 */
    static final String DB_NAME = "jingjing_emoji.db";

    /** 工具类不创建实例。 */
    private EmojiSchema() {}

    /** 建表：表情元数据、专辑、专辑条目。 */
    static void create(SQLiteDatabase db /* 目标库 */) {
        db.execSQL("CREATE TABLE emoji("
                + "md5 TEXT NOT NULL,"
                + "account TEXT NOT NULL,"
                + "name TEXT NOT NULL DEFAULT '',"
                + "source TEXT NOT NULL DEFAULT '" + EmojiLibrary.SOURCE_FAVORITE + "',"
                + "catalog INTEGER NOT NULL DEFAULT 0,"
                + "thumb TEXT NOT NULL DEFAULT '',"
                + "bytes INTEGER NOT NULL DEFAULT 0,"
                + "tags TEXT NOT NULL DEFAULT '',"
                + "descr TEXT NOT NULL DEFAULT '',"
                + "status TEXT NOT NULL DEFAULT '" + EmojiLibrary.STATUS_PENDING + "',"
                + "manual INTEGER NOT NULL DEFAULT 0,"
                + "tries INTEGER NOT NULL DEFAULT 0,"
                + "last_error TEXT NOT NULL DEFAULT '',"
                + "added INTEGER NOT NULL DEFAULT 0,"
                + "updated INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(md5, account))");
        db.execSQL("CREATE INDEX idx_emoji_acct_status ON emoji(account, status, updated)");
        db.execSQL("CREATE TABLE album("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "account TEXT NOT NULL,"
                + "name TEXT NOT NULL,"
                + "created INTEGER NOT NULL DEFAULT 0,"
                + "UNIQUE(account, name))");
        db.execSQL("CREATE TABLE album_item("
                + "album_id INTEGER NOT NULL,"
                + "account TEXT NOT NULL,"
                + "md5 TEXT NOT NULL,"
                + "added INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(album_id, md5))");
        db.execSQL("CREATE INDEX idx_album_item_md5 ON album_item(account, md5)");
    }

    /** 升级：v1 没有账号字段，直接重建，避免把旧数据算到当前账号头上。 */
    static void upgrade(SQLiteDatabase db /* 目标库 */, int oldVersion /* 旧版本号 */,
                        int newVersion /* 新版本号 */) {
        Log.i(TAG, "emoji_db upgrade " + oldVersion + " -> " + newVersion + " (rebuild, account scoped)");
        db.execSQL("DROP TABLE IF EXISTS album_item");
        db.execSQL("DROP TABLE IF EXISTS album");
        db.execSQL("DROP TABLE IF EXISTS emoji");
        create(db);
    }
}