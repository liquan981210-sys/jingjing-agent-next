package fun.sdansku.jingjing;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/** Imports bounded PDF/DOCX text into the existing FAQ store so existing chat/backup flows remain. */
final class KnowledgeImporter {
    static final int MAX_FILE_BYTES = 20 * 1024 * 1024;

    static final class Result {
        final int chunks;
        Result(int chunks) {
            this.chunks = chunks;
        }
    }

    private KnowledgeImporter() {}

    static Result importDocument(Context context, MemoryStore memory, String fileName,
                                 byte[] raw, String scope) throws IOException {
        if (context == null || memory == null) throw new IllegalArgumentException("匯入參數無效。");
        if (raw == null || raw.length == 0) throw new IOException("文件為空。");
        if (raw.length > MAX_FILE_BYTES) throw new IOException("文件超過 20 MB 上限。");
        String name = fileName == null ? "" : fileName.trim();
        String lower = name.toLowerCase(Locale.ROOT);
        List<KnowledgeChunker.Chunk> chunks;
        if (lower.endsWith(".pdf")) {
            chunks = KnowledgeChunker.fromPdf(name, PdfTools.readPages(context, raw));
        } else if (lower.endsWith(".docx")) {
            String text = DocTools.read(raw, name, KnowledgeChunker.MAX_SOURCE_CHARS);
            if (text.contains("…（已截断")) {
                throw new IOException("Word 可擷取文字超過 20,000 字，請拆分文件後再匯入。");
            }
            chunks = KnowledgeChunker.fromDocx(name, text);
        } else {
            throw new IOException("目前只支援 PDF 與 .docx Word 文件。");
        }
        if (chunks.isEmpty()) throw new IOException("文件中沒有可擷取的文字。");

        KnowledgeStore knowledge = new KnowledgeStore(memory);
        SQLiteDatabase db = memory.getWritableDatabase();
        db.beginTransaction();
        try {
            for (KnowledgeChunker.Chunk chunk : chunks) {
                knowledge.add(chunk.question, chunk.text, scope);
            }
            db.setTransactionSuccessful();
        } catch (RuntimeException e) {
            throw new IOException("無法寫入知識庫。", e);
        } finally {
            db.endTransaction();
        }

        return new Result(chunks.size());
    }
}
