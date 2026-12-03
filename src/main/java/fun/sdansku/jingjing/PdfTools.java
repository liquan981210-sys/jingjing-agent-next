package fun.sdansku.jingjing;

import android.content.Context;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Text extraction only; scanned/image-only PDFs are reported as unsupported (no OCR). */
final class PdfTools {
    static final int MAX_BYTES = 20 * 1024 * 1024;
    static final int MAX_PAGES = 200;
    static final int MAX_TEXT_CHARS = KnowledgeChunker.MAX_SOURCE_CHARS;
    private static boolean initialized;

    private PdfTools() {}

    static List<KnowledgeChunker.PageText> readPages(Context context, byte[] raw) throws IOException {
        if (context == null) throw new IOException("无法初始化 PDF 解析器。");
        if (raw == null || raw.length == 0) throw new IOException("PDF 文件为空。");
        if (raw.length > MAX_BYTES) throw new IOException("文件超过 20 MB 上限。");
        initialize(context.getApplicationContext());
        PDDocument document = null;
        try {
            document = PDDocument.load(raw);
            if (document.isEncrypted()) throw new IOException("暂不支持加密或受密码保护的 PDF。");
            int pageCount = document.getNumberOfPages();
            if (pageCount <= 0) throw new IOException("PDF 没有页面。");
            if (pageCount > MAX_PAGES) throw new IOException("PDF 超过 200 页上限，请拆分后再导入。");

            List<KnowledgeChunker.PageText> pages = new ArrayList<>();
            int totalChars = 0;
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(document);
                if (text == null) text = "";
                text = text.replace('\f', '\n').replace('\r', '\n').trim();
                if (text.isEmpty()) continue;
                totalChars += text.length();
                if (totalChars > MAX_TEXT_CHARS) {
                    throw new IOException("PDF 可提取文字超过 20,000 字，请拆分后再导入。");
                }
                pages.add(new KnowledgeChunker.PageText(page, text));
            }
            if (pages.isEmpty()) {
                throw new IOException("PDF 没有可提取的文字；扫描影像 PDF 暂不支持 OCR。");
            }
            return pages;
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("PDF 解析失败，请确认文件未损坏。", e);
        } finally {
            if (document != null) try { document.close(); } catch (IOException ignored) {}
        }
    }

    private static synchronized void initialize(Context context) {
        if (initialized) return;
        PDFBoxResourceLoader.init(context);
        initialized = true;
    }
}
