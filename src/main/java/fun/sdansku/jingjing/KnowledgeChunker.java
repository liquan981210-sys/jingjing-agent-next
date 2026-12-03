package fun.sdansku.jingjing;

import java.util.ArrayList;
import java.util.List;

/** Bounded overlapping chunks keep document context while preserving a human-readable source. */
final class KnowledgeChunker {
    static final int MAX_SOURCE_CHARS = 20_000;
    static final int CHUNK_CHARS = 800;
    static final int OVERLAP_CHARS = 120;
    static final int MAX_CHUNKS = 40;

    static final class Unit {
        final int page;
        final int paragraph;
        final String text;
        Unit(int page, int paragraph, String text) {
            this.page = page;
            this.paragraph = paragraph;
            this.text = text == null ? "" : text.trim();
        }
    }

    static final class Chunk {
        final String question;
        final String text;
        Chunk(String question, String text) {
            this.question = question;
            this.text = text;
        }
    }

    static final class PageText {
        final int page;
        final String text;
        PageText(int page, String text) {
            this.page = page;
            this.text = text == null ? "" : text;
        }
    }

    private static final class Span {
        final Unit unit;
        final int start;
        final int end;
        Span(Unit unit, int start, int end) {
            this.unit = unit;
            this.start = start;
            this.end = end;
        }
    }

    private KnowledgeChunker() {}

    static List<Chunk> fromPdf(String fileName, List<PageText> pages) {
        List<Unit> units = new ArrayList<>();
        if (pages != null) {
            for (PageText page : pages) {
                if (page == null || page.text == null) continue;
                String[] paragraphs = page.text.replace('\r', '\n').split("\\n+");
                int paragraphNo = 0;
                for (String paragraph : paragraphs) {
                    String text = normalize(paragraph);
                    if (!text.isEmpty()) units.add(new Unit(page.page, ++paragraphNo, text));
                }
            }
        }
        return chunk(fileName, units);
    }

    static List<Chunk> fromDocx(String fileName, String text) {
        List<Unit> units = new ArrayList<>();
        String normalized = text == null ? "" : text.replace('\r', '\n');
        String[] paragraphs = normalized.split("\\n+");
        int paragraphNo = 0;
        for (String paragraph : paragraphs) {
            String clean = normalize(paragraph);
            if (!clean.isEmpty()) units.add(new Unit(0, ++paragraphNo, clean));
        }
        return chunk(fileName, units);
    }

    private static List<Chunk> chunk(String fileName, List<Unit> units) {
        List<Chunk> chunks = new ArrayList<>();
        String name = safeFileName(fileName);
        StringBuilder all = new StringBuilder();
        List<Span> spans = new ArrayList<>();
        for (Unit unit : units) {
            if (unit == null || unit.text.isEmpty()) continue;
            if (all.length() > 0) all.append('\n');
            int start = all.length();
            all.append(unit.text);
            spans.add(new Span(unit, start, all.length()));
            if (all.length() > MAX_SOURCE_CHARS) {
                throw new IllegalArgumentException("文件可提取文字超过 20,000 字，请拆分文件后再导入。");
            }
        }
        if (all.length() == 0) return chunks;

        int start = 0;
        while (start < all.length()) {
            int end = Math.min(start + CHUNK_CHARS, all.length());
            if (end < all.length()) end = naturalBreak(all, start, end);
            end = safeSurrogateBoundary(all, end);
            int trimStart = start;
            int trimEnd = end;
            while (trimStart < trimEnd && Character.isWhitespace(all.charAt(trimStart))) trimStart++;
            while (trimEnd > trimStart && Character.isWhitespace(all.charAt(trimEnd - 1))) trimEnd--;
            if (trimEnd > trimStart) {
                int firstPage = 0, lastPage = 0, firstParagraph = 0, lastParagraph = 0;
                for (Span span : spans) {
                    if (span.end <= trimStart) continue;
                    if (span.start >= trimEnd) break;
                    if (firstParagraph == 0) {
                        firstPage = span.unit.page;
                        firstParagraph = span.unit.paragraph;
                    }
                    lastPage = span.unit.page;
                    lastParagraph = span.unit.paragraph;
                }
                String location;
                if (firstPage > 0) {
                    location = firstPage == lastPage
                            ? "第" + firstPage + "页·段落" + firstParagraph + rangeEnd(firstParagraph, lastParagraph)
                            : "第" + firstPage + "–" + lastPage + "页·段落" + firstParagraph + rangeEnd(firstParagraph, lastParagraph);
                } else {
                    location = "段落" + firstParagraph + rangeEnd(firstParagraph, lastParagraph);
                }
                String content = all.substring(trimStart, trimEnd);
                chunks.add(new Chunk("资料：" + name + " · " + location, content));
                if (chunks.size() > MAX_CHUNKS) {
                    throw new IllegalArgumentException("文件分段数量超过 40 段，请拆分文件后再导入。");
                }
            }
            if (end >= all.length()) break;
            int next = end - OVERLAP_CHARS;
            start = Math.max(start + 1, next);
        }
        return chunks;
    }

    private static int naturalBreak(StringBuilder text, int start, int end) {
        int floor = Math.max(start + CHUNK_CHARS * 7 / 10, start + 1);
        for (int i = end - 1; i >= floor; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '。' || c == '！' || c == '？' || c == '；' || c == '.' || c == '!' || c == '?') {
                return i + 1;
            }
        }
        return end;
    }

    private static int safeSurrogateBoundary(StringBuilder text, int end) {
        if (end > 0 && end < text.length()
                && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) return end - 1;
        return end;
    }

    private static String rangeEnd(int first, int last) {
        return last > first ? "–" + last : "";
    }

    private static String normalize(String text) {
        if (text == null) return "";
        return text.replace('\u0000', ' ').replaceAll("[\\t ]+", " ").trim();
    }

    private static String safeFileName(String text) {
        String name = text == null ? "文件" : text.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) name = "文件";
        if (name.length() > 100) name = name.substring(0, 100);
        return name;
    }
}
