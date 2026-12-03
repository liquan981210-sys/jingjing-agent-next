package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/**
 * 记忆与知识库的整库备份与恢复。
 *
 * 从 {@link MemoryStore} 拆出来是因为这一整块只做「把两张表读成 JSON / 再写回两张表」，
 * 不参与建表迁移、检索或向量计算。恢复时的去重与字段清洗仍沿用记忆库自己的规则。
 */
final class MemoryBackup {
    /** 工具类不创建实例。 */
    private MemoryBackup() {}

    /** 导出全部备忘录与知识库条目为一个备份对象。 */
    static JSONObject exportAll(SQLiteDatabase db /* 已打开的库 */) throws JSONException {
        JSONArray memos = new JSONArray();
        Cursor cursor = db.rawQuery("SELECT scope,kind,content,created FROM " + MemoryStore.TABLE
                + " ORDER BY id LIMIT 5000", null);
        try {
            while (cursor.moveToNext()) {
                memos.put(new JSONObject()
                        .put("scope", cursor.getString(0))
                        .put("kind", cursor.getString(1))
                        .put("content", cursor.getString(2))
                        .put("created", cursor.getLong(3)));
            }
        } finally {
            cursor.close();
        }
        JSONArray kb = new JSONArray();
        Cursor kbCursor = db.rawQuery("SELECT question,answer,created FROM " + MemoryStore.KB_TABLE
                + " ORDER BY id LIMIT 1000", null);
        try {
            while (kbCursor.moveToNext()) {
                kb.put(new JSONObject()
                        .put("question", kbCursor.getString(0))
                        .put("answer", kbCursor.getString(1))
                        .put("created", kbCursor.getLong(2)));
            }
        } finally {
            kbCursor.close();
        }
        return new JSONObject()
                .put("app", "fun.sdansku.jingjing")
                .put("version", 1)
                .put("exportedAt", System.currentTimeMillis())
                .put("memos", memos)
                .put("kb", kb);
    }

    /**
     * 从备份 JSON 恢复备忘录与知识库。
     * replace 为 false 时跳过库里已有的重复项。返回 [新增备忘录数, 新增知识条数]。
     */
    static int[] importAll(SQLiteDatabase db /* 已打开的库 */, String json /* 备份原文 */,
                           boolean replace /* 是否先清空 */) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONArray memos = root.optJSONArray("memos");
        JSONArray kb = root.optJSONArray("kb");
        if (memos == null && kb == null) {
            throw new JSONException("Missing memos and kb arrays");
        }
        int addedMemos = 0;
        int addedKb = 0;
        db.beginTransaction();
        try {
            Set<String> seenMemos = new HashSet<>();
            Set<String> seenKb = new HashSet<>();
            if (replace) {
                db.delete(MemoryStore.TABLE, null, null);
                db.delete(MemoryStore.KB_TABLE, null, null);
            } else {
                loadExistingMemos(db, seenMemos);
                loadExistingKb(db, seenKb);
            }
            if (memos != null) {
                for (int i = 0; i < memos.length(); i++) {
                    JSONObject memo = memos.optJSONObject(i);
                    if (memo == null) continue;
                    String scope = MemoryStore.normalizeScope(memo.optString("scope", ""));
                    String kind = MemoryStore.normalizeKind(memo.optString("kind", MemoryStore.KIND_TURN));
                    String content = MemoryStore.capContent(memo.optString("content", ""));
                    long created = memo.optLong("created", System.currentTimeMillis());
                    String signature = scope + "\0" + kind + "\0" + content + "\0" + created;
                    if (!seenMemos.add(signature)) continue;
                    ContentValues values = new ContentValues(4);
                    values.put("scope", scope);
                    values.put("kind", kind);
                    values.put("content", content);
                    values.put("created", created);
                    db.insertOrThrow(MemoryStore.TABLE, null, values);
                    addedMemos++;
                }
            }
            if (kb != null) {
                for (int i = 0; i < kb.length(); i++) {
                    JSONObject entry = kb.optJSONObject(i);
                    if (entry == null) continue;
                    String question = entry.optString("question", "").trim();
                    String answer = entry.optString("answer", "").trim();
                    if (question.isEmpty() || answer.isEmpty()) continue;
                    if (question.length() > 200) question = question.substring(0, 200);
                    if (answer.length() > 1000) answer = answer.substring(0, 1000);
                    String signature = question + "\0" + answer;
                    if (!seenKb.add(signature)) continue;
                    ContentValues values = new ContentValues(3);
                    values.put("question", question);
                    values.put("answer", answer);
                    values.put("created", entry.optLong("created", System.currentTimeMillis()));
                    db.insertOrThrow(MemoryStore.KB_TABLE, null, values);
                    addedKb++;
                }
            }
            db.setTransactionSuccessful();
            return new int[]{addedMemos, addedKb};
        } finally {
            db.endTransaction();
        }
    }

    /** 读出库里已有的备忘录签名，用于跳过重复。 */
    private static void loadExistingMemos(SQLiteDatabase db /* 已打开的库 */,
                                          Set<String> into /* 收集签名的集合 */) {
        Cursor cursor = db.rawQuery(
                "SELECT scope,kind,content,created FROM " + MemoryStore.TABLE, null);
        try {
            while (cursor.moveToNext()) {
                into.add(cursor.getString(0) + "\0" + cursor.getString(1) + "\0"
                        + cursor.getString(2) + "\0" + cursor.getLong(3));
            }
        } finally {
            cursor.close();
        }
    }

    /** 读出库里已有的知识条目签名，用于跳过重复。 */
    private static void loadExistingKb(SQLiteDatabase db /* 已打开的库 */,
                                       Set<String> into /* 收集签名的集合 */) {
        Cursor cursor = db.rawQuery(
                "SELECT question,answer FROM " + MemoryStore.KB_TABLE, null);
        try {
            while (cursor.moveToNext()) {
                into.add(cursor.getString(0) + "\0" + cursor.getString(1));
            }
        } finally {
            cursor.close();
        }
    }
}