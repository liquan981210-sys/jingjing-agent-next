package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** App-local long-term memory: bounded memo rows per conversation scope. Synchronous. */
public final class MemoryStore extends SQLiteOpenHelper {
    public static final String KIND_TURN = "turn";
    public static final String KIND_SUMMARY = "summary";
    /** 具体事实（personFact）：独立存储，不并进 summary 印象。 */
    public static final String KIND_FACT = "fact";

    private static final String DATABASE_NAME = "jingjing_memory.db";
    private static final int DATABASE_VERSION = 6;
    static final String TABLE = "memos";
    static final String KB_TABLE = "kb";
    private static final String SCOPE_WHERE = "scope = ?";

    /** Writes are bounded: trimmed content never exceeds this many chars. */
    private static final int MAX_CONTENT_LENGTH = 1000;
    private static final int MAX_SCOPE_LENGTH = 400;
    private static final int MAX_KIND_LENGTH = 32;
    private static final int MAX_LIMIT = 50;

    public MemoryStore(Context context) {
        super(context.getApplicationContext(), DATABASE_NAME, null, DATABASE_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "scope TEXT NOT NULL, "
                + "kind TEXT NOT NULL, "
                + "content TEXT NOT NULL, "
                + "created INTEGER NOT NULL, "
                + "vec BLOB, "
                + "vec_model TEXT, "
                + "source TEXT, "
                + "last_used INTEGER)");
        db.execSQL("CREATE INDEX IF NOT EXISTS memos_scope_id ON " + TABLE + " (scope, id)");
        // 知识库按房间隔离：scope 为会话键；历史行迁移后默认为空串（历史共享桶）
        db.execSQL("CREATE TABLE IF NOT EXISTS " + KB_TABLE + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "question TEXT NOT NULL, "
                + "answer TEXT NOT NULL, "
                + "created INTEGER NOT NULL, "
                + "scope TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX IF NOT EXISTS kb_scope_id ON " + KB_TABLE + " (scope, id)");
    }

    /**
     * A schema bump keeps existing rows in both memos and kb: each existing
     * table is renamed, recreated via onCreate, and copied across shared columns.
     */
    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        boolean hadMemos = tableExists(db, TABLE);
        boolean hadKb = tableExists(db, KB_TABLE);
        if (hadMemos) {
            db.execSQL("DROP TABLE IF EXISTS " + TABLE + "_old");
            db.execSQL("ALTER TABLE " + TABLE + " RENAME TO " + TABLE + "_old");
            db.execSQL("DROP INDEX IF EXISTS memos_scope_id");
        }
        if (hadKb) {
            db.execSQL("DROP TABLE IF EXISTS " + KB_TABLE + "_old");
            db.execSQL("ALTER TABLE " + KB_TABLE + " RENAME TO " + KB_TABLE + "_old");
        }
        onCreate(db);
        if (hadMemos) copyAndDropOld(db, TABLE + "_old", TABLE);
        if (hadKb) copyAndDropOld(db, KB_TABLE + "_old", KB_TABLE);
    }

    private static boolean tableExists(SQLiteDatabase db, String table) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", new String[]{table});
            return c.moveToFirst();
        } finally {
            if (c != null) c.close();
        }
    }

    private static void copyAndDropOld(SQLiteDatabase db, String old, String table) {
        List<String> shared = sharedColumns(db, old, table);
        if (!shared.isEmpty()) {
            StringBuilder cols = new StringBuilder();
            for (String c : shared) {
                if (cols.length() > 0) cols.append(',');
                cols.append(c);
            }
            db.execSQL("INSERT INTO " + table + " (" + cols + ") SELECT " + cols + " FROM " + old);
        }
        db.execSQL("DROP TABLE IF EXISTS " + old);
    }

    private static List<String> sharedColumns(SQLiteDatabase db, String left, String right) {
        List<String> a = columns(db, left);
        List<String> b = columns(db, right);
        List<String> out = new ArrayList<>();
        for (String c : a) if (b.contains(c)) out.add(c);
        return out;
    }

    private static List<String> columns(SQLiteDatabase db, String table) {
        List<String> out = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("PRAGMA table_info(" + table + ")", null);
            while (cursor.moveToNext()) out.add(cursor.getString(1));
        } catch (RuntimeException ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return out;
    }

    /** Writes every memo as TSV; returns the row count. Used by /导出记忆. */
    public int exportTo(java.io.File out) throws java.io.IOException {
        java.io.BufferedWriter writer = null;
        Cursor cursor = null;
        int rows = 0;
        try {
            writer = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(out), "UTF-8"));
            writer.write("# jingjing memory export\n# scope\tkind\tcreated\tcontent\n");
            cursor = getReadableDatabase().rawQuery(
                    "SELECT scope,kind,created,content FROM " + TABLE + " ORDER BY id", null);
            while (cursor.moveToNext()) {
                writer.write(cursor.getString(0));
                writer.write('\t');
                writer.write(cursor.getString(1));
                writer.write('\t');
                writer.write(String.valueOf(cursor.getLong(2)));
                writer.write('\t');
                writer.write(cursor.getString(3).replace('\n', ' ').replace('\t', ' '));
                writer.write('\n');
                rows++;
            }
            return rows;
        } finally {
            if (cursor != null) cursor.close();
            if (writer != null) {
                try { writer.close(); } catch (java.io.IOException ignored) {}
            }
        }
    }

    /** Appends one memo; content is trimmed and capped, blank content is rejected. */
    public long addMemo(String scope, String kind, String content) {
        String key = normalizeScope(scope);
        String type = normalizeKind(kind);
        String text = capContent(content);
        ContentValues values = new ContentValues(4);
        values.put("scope", key);
        values.put("kind", type);
        values.put("content", text);
        values.put("created", System.currentTimeMillis());
        return getWritableDatabase().insertOrThrow(TABLE, null, values);
    }

    /** 写一条具体事实（personFact）：kind=fact，记录来源与最后使用时间；返回行 id。 */
    public long addFact(String scope /* 账号与会话作用域 */, String content /* 事实正文 */, String source /* 来源，如「对话」 */) {
        String key = normalizeScope(scope);
        String text = capContent(content);
        long now = System.currentTimeMillis();
        ContentValues values = new ContentValues(6);
        values.put("scope", key);
        values.put("kind", KIND_FACT);
        values.put("content", text);
        values.put("created", now);
        values.put("source", source == null ? "" : source.trim());
        values.put("last_used", now);
        return getWritableDatabase().insertOrThrow(TABLE, null, values);
    }

    /** 最近的若干条具体事实（不含原话/总结），新→旧；供独立注入，不并进印象。 */
    public List<String> recentFacts(String scope /* 账号与会话作用域 */, int limit /* 最多几条 */) {
        int max = clampLimit(limit);
        List<String> out = new ArrayList<>();
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT content FROM " + TABLE + " WHERE " + SCOPE_WHERE
                        + " AND kind = ? ORDER BY id DESC LIMIT " + max,
                new String[]{normalizeScope(scope), KIND_FACT});
        try {
            while (cursor.moveToNext()) out.add(cursor.getString(0));
        } finally {
            cursor.close();
        }
        return out;
    }

    /** 标记那条事实被用过（更新 last_used），供后续按新鲜度排序。 */
    public void touchFact(long id /* 事实行 id */) {
        ContentValues values = new ContentValues(1);
        values.put("last_used", System.currentTimeMillis());
        try {
            getWritableDatabase().update(TABLE, values, "id = ?", new String[]{String.valueOf(id)});
        } catch (RuntimeException ignored) {
        }
    }

    // ---------------- 向量记忆（v4） ----------------

    /** 向量召回最多扫这么多条旧记忆，避免全表加载把手机拖慢。 */
    private static final int VECTOR_SCAN_LIMIT = 400;

    /**
     * 带向量写入。vec 为 null 或 model 为空时等价于 {@link #addMemo}，
     * 这样没配 embedding 的机器行为完全不变。
     */
    public long addMemoWithVector(String scope, String kind, String content, float[] vec, String model) {
        String key = normalizeScope(scope);
        String type = normalizeKind(kind);
        String text = capContent(content);
        ContentValues values = new ContentValues(6);
        values.put("scope", key);
        values.put("kind", type);
        values.put("content", text);
        values.put("created", System.currentTimeMillis());
        byte[] blob = EmbeddingClient.toBytes(vec);
        if (blob != null && model != null && !model.trim().isEmpty()) {
            values.put("vec", blob);
            values.put("vec_model", model.trim());
        }
        return getWritableDatabase().insertOrThrow(TABLE, null, values);
    }

    /** 给一条旧记忆补写向量；失败返回 false（不抛）。 */
    public boolean setVector(long id, float[] vec, String model) {
        byte[] blob = EmbeddingClient.toBytes(vec);
        if (blob == null || model == null || model.trim().isEmpty()) return false;
        ContentValues values = new ContentValues(2);
        values.put("vec", blob);
        values.put("vec_model", model.trim());
        try {
            return getWritableDatabase().update(TABLE, values, "id = ?", new String[]{String.valueOf(id)}) > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 还没有向量的条目，返回 {id, content} 二元组，新→旧。
     * 供后台补算用，一次取少量避免长时间占用写锁。
     */
    public List<String[]> unvectorized(String scope, int limit) {
        int max = limit <= 0 ? 1 : Math.min(limit, MAX_LIMIT);
        List<String[]> out = new ArrayList<>();
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT id, content FROM " + TABLE + " WHERE " + SCOPE_WHERE
                        + " AND vec IS NULL ORDER BY id DESC LIMIT " + max,
                new String[]{normalizeScope(scope)});
        try {
            while (cursor.moveToNext()) {
                out.add(new String[]{String.valueOf(cursor.getLong(0)), cursor.getString(1)});
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    /**
     * 向量召回：同 scope、同向量模型，按余弦相似度排序，只返回超过 minScore 的条目。
     * query 为空或模型不匹配时返回空列表，调用方据此退回关键词召回。
     */
    public List<String> searchVector(String scope, float[] query, String model, int limit, double minScore) {
        List<String> out = new ArrayList<>();
        if (query == null || query.length == 0 || model == null || model.trim().isEmpty()) return out;
        final int max = clampLimit(limit);
        final String m = model.trim();
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT content, vec FROM " + TABLE + " WHERE " + SCOPE_WHERE
                        + " AND vec_model = ? AND vec IS NOT NULL ORDER BY id DESC LIMIT " + VECTOR_SCAN_LIMIT,
                new String[]{normalizeScope(scope), m});
        ArrayList<double[]> scored = new ArrayList<>();
        ArrayList<String> texts = new ArrayList<>();
        try {
            while (cursor.moveToNext()) {
                float[] vec = EmbeddingClient.fromBytes(cursor.getBlob(1));
                double score = EmbeddingClient.cosine(query, vec);
                if (score < minScore) continue;
                scored.add(new double[]{score, texts.size()});
                texts.add(cursor.getString(0));
            }
        } catch (RuntimeException e) {
            return out;
        } finally {
            cursor.close();
        }
        java.util.Collections.sort(scored, new java.util.Comparator<double[]>() {
            @Override public int compare(double[] a, double[] b) {
                return Double.compare(b[0], a[0]);
            }
        });
        for (int i = 0; i < scored.size() && out.size() < max; i++) {
            out.add(texts.get((int) scored.get(i)[1]));
        }
        return out;
    }

    /** Newest-first memo contents of one scope. */
    public List<String> recent(String scope, int limit) {
        return select(normalizeScope(scope), null, clampLimit(limit));
    }

    /** Newest-first turn memos of one scope, used for the rolling summary. */
    public List<String> recentTurns(String scope, int limit) {
        return select(normalizeScope(scope), KIND_TURN, clampLimit(limit));
    }

    /** Newest-first memos whose content contains any keyword; at most limit rows. */
    public List<String> search(String scope, String[] keywords, int limit) {
        String key = normalizeScope(scope);
        int max = clampLimit(limit);
        List<String> out = new ArrayList<>();
        if (keywords == null || keywords.length == 0) {
            return out;
        }
        StringBuilder where = new StringBuilder(SCOPE_WHERE);
        List<String> args = new ArrayList<>();
        args.add(key);
        int usable = 0;
        for (String keyword : keywords) {
            String word = keyword == null ? "" : keyword.trim();
            if (word.isEmpty() || word.length() > 32) {
                continue;
            }
            where.append(usable == 0 ? " AND (" : " OR ");
            where.append("content LIKE ? ESCAPE '\\'");
            args.add("%" + escapeLike(word) + "%");
            usable++;
            if (usable >= 8) {
                break;
            }
        }
        if (usable == 0) {
            return out;
        }
        where.append(")");
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT content FROM " + TABLE + " WHERE " + where
                        + " ORDER BY id DESC LIMIT " + max,
                args.toArray(new String[0]));
        try {
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    /** Deletes every memo of one scope; returns the number of removed rows. */
    public int clearScope(String scope) {
        return getWritableDatabase().delete(TABLE, SCOPE_WHERE, new String[]{normalizeScope(scope)});
    }

    /** Total memo rows in one scope, including summaries. */
    public int count(String scope) {
        return countWhere(normalizeScope(scope), null);
    }

    /** Turn memos only, so summaries never shift the every-10-turns cadence. */
    public int countTurns(String scope) {
        return countWhere(normalizeScope(scope), KIND_TURN);
    }

    private List<String> select(String scope, String kind, int limit) {
        List<String> out = new ArrayList<>();
        String where = kind == null ? SCOPE_WHERE : SCOPE_WHERE + " AND kind = ?";
        String[] args = kind == null ? new String[]{scope} : new String[]{scope, kind};
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT content FROM " + TABLE + " WHERE " + where
                        + " ORDER BY id DESC LIMIT " + limit, args);
        try {
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    private int countWhere(String scope, String kind) {
        String where = kind == null ? SCOPE_WHERE : SCOPE_WHERE + " AND kind = ?";
        String[] args = kind == null ? new String[]{scope} : new String[]{scope, kind};
        Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM " + TABLE + " WHERE " + where, args);
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }

    private static int clampLimit(int limit) {
        return limit < 1 ? 1 : (limit > MAX_LIMIT ? MAX_LIMIT : limit);
    }

    static String normalizeScope(String scope) {
        if (scope == null) {
            throw new IllegalArgumentException("Scope must not be null");
        }
        // 结构归一交给 ScopeKey：拆开 hook 的 账号|会话 复合值、补 self、清掉会破坏三段结构的字符。
        // 归一不了说明这条写入本身就定位不到会话，宁可不落库也不要静默串进别人的链。
        String key = ScopeKey.normalize(scope);
        if (key == null || key.isEmpty() || key.length() > MAX_SCOPE_LENGTH
                || key.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid scope");
        }
        return key;
    }

    static String normalizeKind(String kind) {
        String type = kind == null ? "" : kind.trim();
        if (type.isEmpty()) {
            return KIND_TURN;
        }
        return type.length() > MAX_KIND_LENGTH ? type.substring(0, MAX_KIND_LENGTH) : type;
    }

    /** Trim, then cap at MAX_CONTENT_LENGTH without splitting a surrogate pair. */
    static String capContent(String content) {
        if (content == null) {
            throw new IllegalArgumentException("Memo content must not be null");
        }
        String text = content.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Memo content must not be blank");
        }
        if (text.length() <= MAX_CONTENT_LENGTH) {
            return text;
        }
        int end = MAX_CONTENT_LENGTH;
        if (Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** 导出全部备忘录与知识库条目为一个备份对象。 */
    public JSONObject exportBackupJson() throws JSONException {
        return MemoryBackup.exportAll(getReadableDatabase());
    }

    /** 从备份恢复；replace 为 false 时跳过重复。返回 [备忘录数, 知识条数]。 */
    public int[] importBackupJson(String json /* 备份原文 */, boolean replace /* 是否先清空 */) throws JSONException {
        return MemoryBackup.importAll(getWritableDatabase(), json, replace);
    }


    private static String escapeLike(String word) {
        StringBuilder out = new StringBuilder(word.length() + 8);
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            if (ch == '\\' || ch == '%' || ch == '_') {
                out.append('\\');
            }
            out.append(ch);
        }
        return out.toString();
    }
}