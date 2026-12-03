package fun.sdansku.jingjing;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把网页源码转成可读正文：去标签、解实体、识别导航块、压空白。
 *
 * 从 {@link WebTools} 拆出来是因为这一整块只做「HTML 字符串到纯文本」的变换，
 * 不涉及网络、不涉及出网策略，单独成类后既能独立测试，也让联网工具只关心取回什么。
 */
final class HtmlTextOps {
        static final int FETCH_CACHE_CHARS = 24_000;
        static final Pattern COMMENT = Pattern.compile("(?s)<!--.*?-->");
        static final Pattern DROP_BLOCK = Pattern.compile(
                "(?is)<(script|style|noscript|template|svg|canvas|iframe|object|embed|form|nav|footer|aside|button|select|head)\\b[^>]*>.*?</\\1\\s*>");
        static final Pattern TITLE_TAG = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
        static final Pattern BLOCK_END = Pattern.compile(
                "(?i)</?(br|p|div|li|ul|ol|dl|tr|td|th|table|h[1-6]|section|article|blockquote|dd|dt|pre|hr|main|header)\\b[^>]*>");

    /** 工具类不创建实例。 */
    private HtmlTextOps() {}

    static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    static String safe(String raw) {
        return raw == null ? "" : raw.replace("\u0000", "").trim();
    }

    /** 去标签 + 反转义实体 + 压空白，结果只当数据用。 */
    static String text(String html) {
        if (html == null) return "";
        String s = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("<[^>]+>", "");
        s = unescape(s);
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /** 必应会把 &ensp; / &#0183; / &#176; 混在摘要里，不还原模型就读到一串乱码。 */
    static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '&') { sb.append(c); i++; continue; }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 10) { sb.append(c); i++; continue; }
            String body = s.substring(i + 1, semi);
            String rep = null;
            if (body.startsWith("#")) {
                try {
                    int code = body.length() > 1 && (body.charAt(1) == 'x' || body.charAt(1) == 'X')
                            ? Integer.parseInt(body.substring(2), 16)
                            : Integer.parseInt(body.substring(1));
                    if (code > 0 && code <= 0x10FFFF) rep = new String(Character.toChars(code));
                } catch (RuntimeException ignored) {}
            } else {
                switch (body) {
                    case "nbsp": case "ensp": case "emsp": case "thinsp": rep = " "; break;
                    case "amp": rep = "&"; break;
                    case "lt": rep = "<"; break;
                    case "gt": rep = ">"; break;
                    case "quot": rep = "\""; break;
                    case "apos": rep = "'"; break;
                    case "middot": rep = "·"; break;
                    case "hellip": rep = "…"; break;
                    case "ndash": rep = "–"; break;
                    case "mdash": rep = "—"; break;
                    case "deg": rep = "°"; break;
                    case "times": rep = "×"; break;
                    // 版权行几乎每页都有，还原不出来模型会看到字面 &copy;
                    case "copy": rep = "©"; break;
                    case "reg": rep = "®"; break;
                    case "trade": rep = "™"; break;
                    case "laquo": rep = "«"; break;
                    case "raquo": rep = "»"; break;
                    default: rep = null;
                }
            }
            if (rep == null) { sb.append(c); i++; }
            else { sb.append(rep); i = semi + 1; }
        }
        return sb.toString();
    }

    /** 截断时不留半个代理对，否则模型会收到一个 U+FFFD。 */
    static String cutSafe(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    static String titleOf(String html) {
        if (html == null) return "";
        Matcher m = TITLE_TAG.matcher(html);
        if (!m.find()) return "";
        return cutSafe(text(m.group(1)), 120);
    }

    /**
     * HTML → 纯文本：先丢掉脚本/样式/导航等噪声块，把块级标签当换行，
     * 再按块丢导航（短文本即链接 = 导航项），最后压行内空白、去掉相邻重复行。
     */
    static String extractText(String html) {
        if (html == null || html.isEmpty()) return "";
        String s = COMMENT.matcher(html).replaceAll(" ");
        s = DROP_BLOCK.matcher(s).replaceAll("\n");
        s = BLOCK_END.matcher(s).replaceAll("\n");

        StringBuilder sb = new StringBuilder(Math.min(s.length() / 2, FETCH_CACHE_CHARS + 1024));
        String prev = null;
        int start = 0;
        while (start <= s.length()) {
            int nl = s.indexOf('\n', start);
            String raw = nl < 0 ? s.substring(start) : s.substring(start, nl);
            start = nl < 0 ? s.length() + 1 : nl + 1;
            int links = countLinks(raw);
            String line = collapse(unescape(stripTags(raw)));
            if (line.isEmpty()) continue;
            if (isNavChunk(links, line)) continue;
            if (line.equals(prev)) continue;
            sb.append(line).append('\n');
            prev = line;
            if (sb.length() >= FETCH_CACHE_CHARS + 512) break;
        }
        return sb.toString().trim();
    }

    /**
     * 去标签。块是按块级标签切出来的，标签属性里带换行时（<a href="…\n…"）会在行尾留下
     * `<a href="` 这种半截，所以在整段 s 上做两遍：行尾未闭合的、以及上一行标签的尾巴。
     */
    static String stripTags(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String t = raw.replaceAll("<[^>]*$", " ");
        t = t.replaceAll("^[^<]*>", " ");
        return t.replaceAll("<[^>]*>", " ");
    }

    static int countLinks(String raw) {
        return countOf(raw, "<a ") + countOf(raw, "<a>") + countOf(raw, "<a\n") + countOf(raw, "<a\t");
    }

    static int countOf(String s, String sub) {
        if (s == null || sub == null || sub.isEmpty()) return 0;
        int n = 0;
        int i = s.indexOf(sub);
        while (i >= 0) {
            n++;
            i = s.indexOf(sub, i + sub.length());
        }
        return n;
    }

    /**
     * 导航噪声判定：导航项的形态是「一个链接 + 很短」，栏目条是「一堆链接 + 每段都很短」。
     * 阈值刻意偏保守——正文段落里带两三个链接不会被误杀，因为长度够。
     */
    static boolean isNavChunk(int links, String line) {
        if (links <= 0) return false;
        if (line.isEmpty()) return true;
        if (links == 1 && line.length() < 24) return true;
        if (links >= 3 && line.length() / links < 10) return true;
        return false;
    }

    static String collapse(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder b = new StringBuilder(raw.length());
        boolean space = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ' || c == '\t' || c == '\u00A0' || c == '\u3000' || c <= 0x1F) {
                space = true;
                continue;
            }
            if (space && b.length() > 0) b.append(' ');
            space = false;
            b.append(c);
        }
        return b.toString();
    }

}
