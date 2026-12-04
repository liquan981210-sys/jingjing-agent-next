package fun.sdansku.jingjing;

import android.content.ContentValues;
import android.database.Cursor;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Local Q&A knowledge base stored in the "kb" table alongside MemoryStore. */
final class KnowledgeStore {
    static final class Entry extends KnowledgeSearch.Candidate {
        final long created;

        Entry(long id, String question, String answer, long created) {
            super(id, question, answer);
            this.created = created;
        }
    }

    private static final String TAG = BridgeServer.TAG;
    private static final int MAX_QUESTION = 200;
    private static final int MAX_ANSWER = 1000;
    private static final int MAX_SCAN = 300;
    private static final int MAX_HITS = 3;
    private static final int MAX_BLOCK_CHARS = 4200;
    private static final String HEAD = "[参考知识：以下是本地问答或导入文件片段。采用内容时必须引用完整来源标签（含文件名与页码/段落）；不要把推测写成文件事实。若片段不足以回答，请说明未找到依据。]\n";
    private static final String TAIL = "[/参考知识]\n\n";
    private static final String NO_MATCH = "[本地知识库未找到匹配条目。若问题涉及本地资料、业务规则或导入文件，请明确说明没有查到本地依据，不要猜测或编造来源；一般知识问题可正常回答，并说明并非来自本地知识库。]\n\n";
    private static final String LOOKUP_ERROR = "[当前无法读取本地知识库。若问题涉及本地资料、业务规则或导入文件，请说明暂时无法确认，不要猜测或伪造来源。]\n\n";

    private final MemoryStore db;

    KnowledgeStore(MemoryStore db) {
        this.db = db;
    }

    /** 写入一条知识；scope 为空串表示历史共享桶（面板手工录入）。 */
    long add(String question, String answer, String scope) {
        String q = cap(question, MAX_QUESTION, "问题");
        String a = cap(answer, MAX_ANSWER, "答案");
        ContentValues v = new ContentValues(4);
        v.put("question", q);
        v.put("answer", a);
        v.put("created", System.currentTimeMillis());
        v.put("scope", scope == null ? "" : scope.trim());
        return db.getWritableDatabase().insertOrThrow(MemoryStore.KB_TABLE, null, v);
    }

    /** 只允许删除本房间的条目：id + scope 双条件，防止跨房间误删。 */
    int delete(long id, String scope) {
        return db.getWritableDatabase().delete(
                MemoryStore.KB_TABLE, "id = ? AND scope = ?",
                new String[]{String.valueOf(id), scope == null ? "" : scope.trim()});
    }

    int count(String scope) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM " + MemoryStore.KB_TABLE + " WHERE scope = ?",
                new String[]{scope == null ? "" : scope.trim()});
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally {
            c.close();
        }
    }

    List<Entry> list(int limit, String scope) {
        int cap = limit < 1 ? 1 : Math.min(limit, MAX_SCAN);
        List<Entry> out = new ArrayList<>();
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT id,question,answer,created FROM " + MemoryStore.KB_TABLE
                        + " WHERE scope = ? ORDER BY id DESC LIMIT " + cap,
                new String[]{scope == null ? "" : scope.trim()});
        try {
            while (c.moveToNext()) {
                out.add(new Entry(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3)));
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** Local synonym-aware retrieval first, with conservative keyword matches as a fallback/supplement. */
    List<Entry> search(String query, int limit, String scope) {
        if (query == null || query.trim().isEmpty()) return Collections.emptyList();
        return KnowledgeSearch.retrieve(query, list(MAX_SCAN, scope), Math.max(1, Math.min(limit, 50)));
    }

    static String recallBlock(MemoryStore memory, String query, String scope) {
        try {
            List<Entry> hits = new KnowledgeStore(memory).search(query, MAX_HITS, scope);
            if (hits.isEmpty()) {
                Log.i(TAG, "kb_recall n=0");
                return NO_MATCH;
            }
            StringBuilder block = new StringBuilder(HEAD);
            int used = 0;
            for (Entry e : hits) {
                String line = "来源：" + KnowledgeSearch.sourceLabel(e) + "\n问："
                        + oneLine(e.question, 180) + "\n答：" + oneLine(e.answer, 800) + "\n";
                if (block.length() + line.length() + TAIL.length() > MAX_BLOCK_CHARS) break;
                block.append(line);
                used++;
            }
            if (used == 0) {
                Log.i(TAG, "kb_recall n=0");
                return "";
            }
            Log.i(TAG, "kb_recall n=" + used);
            return block.append(TAIL).toString();
        } catch (RuntimeException e) {
            Log.i(TAG, "kb_recall n=0");
            return LOOKUP_ERROR;
        }
    }

    private static String oneLine(String text, int cap) {
        if (text == null) return "";
        String line = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (line.length() <= cap) return line;
        int end = cap;
        if (Character.isHighSurrogate(line.charAt(end - 1)) && Character.isLowSurrogate(line.charAt(end))) end--;
        return line.substring(0, end);
    }

    private static String cap(String raw, int max, String label) {
        if (raw == null) throw new IllegalArgumentException(label + "不能为空");
        String t = raw.trim();
        if (t.isEmpty()) throw new IllegalArgumentException(label + "不能为空");
        if (t.length() <= max) return t;
        int end = max;
        if (Character.isHighSurrogate(t.charAt(end - 1)) && Character.isLowSurrogate(t.charAt(end))) end--;
        return t.substring(0, end);
    }
}
