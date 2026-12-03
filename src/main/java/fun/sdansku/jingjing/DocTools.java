package fun.sdansku.jingjing;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

/**
 * 把微信里收到的文档字节流解析成模型可读的纯文本。
 *
 * 覆盖：.csv / .xlsx / .docx / .txt .md .json .log .xml（纯文本兜底）。
 * 只用 JDK 标准库：java.util.zip 读压缩包、javax.xml.parsers 解析 OOXML、java.nio.charset 猜编码。
 *
 * 硬约束（保守，宁可少给也不打穿）：
 *  - 纯函数，不碰文件系统、不联网、不写日志；同一个 byte[] 多次调用结果一致
 *  - 解压有总量上限（32MB）和单条目上限（8MB），防 zip bomb；条目名不落盘，只用内存 key
 *  - XML 一律禁 DOCTYPE / 外部实体（OOXML 不需要 DTD，这样 XXE 与实体膨胀直接失效）
 *  - .csv 最多 200 行；.xlsx 每个工作表最多 60 行 × 30 列；.docx 最多 400 段；单格最多 800 字
 *  - 最外层继续按 maxChars 截断，返回长度 <= maxChars + 截断标记
 */
final class DocTools {

    /** 调用方没给 maxChars（或给了 <=0）时的默认值。 */
    private static final int DEFAULT_MAX_CHARS = 6_000;
    /** 硬上限；再大也不吐，避免一次性把模型的上下文打满。 */
    private static final int ABS_MAX_CHARS = 20_000;

    private static final int CSV_MAX_ROWS = 200;
    /** 扫描 worksheet 时最多看多少 <row>，防止 100 万行空表把 CPU 吃光。 */
    private static final int DOCX_MAX_LINES = 400;

    private static final int MAX_CELL_CHARS = 800;


    private static final String TRUNCATED = "\n…（已截断，原文更长）";

    private DocTools() {}

    /* ================= 入口 ================= */

    /**
     * 按扩展名（小写）分发解析。
     *
     * @param raw      文档原始字节（微信下载下来的 content，可能带 BOM）
     * @param fileName 原始文件名或路径，只取最后一个 '.' 之后作为扩展名
     * @param maxChars 返回文本的字符上限；<=0 走默认 6000，>20000 夹到 20000
     * @throws IOException 空文件、损坏的压缩包 / XML、不支持的扩展名
     */
    static String read(byte[] raw, String fileName, int maxChars) throws IOException {
        if (raw == null || raw.length == 0) {
            throw new IOException("文件是空的，读不到内容。");
        }
        int limit = clampMaxChars(maxChars);
        String ext = extension(fileName);
        String text;
        switch (ext) {
            case "csv":
                text = readDelimited(raw, ',');
                break;
            case "tsv":
                text = readDelimited(raw, '\t');
                break;
            case "xlsx":
                text = XlsxReader.readXlsx(raw);
                break;
            case "docx":
                text = readDocx(raw);
                break;
            case "txt":
            case "text":
            case "md":
            case "markdown":
            case "json":
            case "log":
            case "xml":
            case "htm":
            case "html":
                text = readPlainText(raw);
                break;
            case "xls":
            case "doc":
                throw new IOException("旧版 ." + ext + " 是二进制复合文档，这里解析不了，请另存为 .xlsx / .docx 再发。");
            case "":
                throw new IOException("文件没有扩展名，无法判断格式。");
            default:
                throw new IOException("暂不支持 ." + ext + " 格式的文档。");
        }
        return truncate(text, limit);
    }

    private static int clampMaxChars(int maxChars) {
        if (maxChars <= 0) return DEFAULT_MAX_CHARS;
        return Math.min(maxChars, ABS_MAX_CHARS);
    }

    private static String extension(String fileName) {
        if (fileName == null) return "";
        String name = fileName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 截断到 limit 字符，不把代理对劈成两半，末尾带统一标记。 */
    private static String truncate(String text, int limit) {
        if (text == null) return "";
        String body = text.trim();
        if (body.length() <= limit) return body;
        int cut = limit;
        if (cut > 0 && Character.isHighSurrogate(body.charAt(cut - 1))) cut--;
        return body.substring(0, cut) + TRUNCATED;
    }

    /* ================= 纯文本 ================= */

    private static String readPlainText(byte[] raw) {
        return TextDecoding.normalizeLines(TextDecoding.decodeText(raw));
    }


    /* ================= CSV ================= */

    private static String readDelimited(byte[] raw, char delimiter) {
        String text = TextDecoding.decodeText(raw);
        // 多解析一行，才能判断「是不是还有第 201 行」并打上截断标记。
        List<List<String>> rows = parseDelimited(text, delimiter, CSV_MAX_ROWS + 1);

        StringBuilder out = new StringBuilder();
        int printed = 0;
        boolean more = false;
        for (List<String> row : rows) {
            if (isBlankRow(row)) continue;
            if (printed >= CSV_MAX_ROWS) { more = true; break; }
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) line.append(" | ");
                line.append(cleanCell(row.get(i)));
            }
            String value = line.toString().trim();
            if (value.isEmpty()) continue;
            if (printed > 0) out.append('\n');
            out.append(value);
            printed++;
        }
        if (more) out.append("\n…（仅显示前 ").append(CSV_MAX_ROWS).append(" 行）");
        return out.toString();
    }

    /**
     * 简易 RFC4180：双引号包裹的字段里允许逗号和换行，"" 表示一个引号。
     * 只在字段开头（cell 为空）时才把引号当起始符，避免把 3" 屏 这种内容吃掉。
     */
    private static List<List<String>> parseDelimited(String text, char delimiter, int maxRows) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        int length = text.length();
        for (int i = 0; i < length && rows.size() < maxRows; i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < length && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
                continue;
            }
            if (ch == '"' && cell.length() == 0) {
                quoted = true;
                continue;
            }
            if (ch == delimiter) {
                row.add(cell.toString());
                cell.setLength(0);
                continue;
            }
            if (ch == '\r' || ch == '\n') {
                if (ch == '\r' && i + 1 < length && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
                continue;
            }
            cell.append(ch);
        }
        if (rows.size() < maxRows && (cell.length() > 0 || !row.isEmpty())) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    private static boolean isBlankRow(List<String> row) {
        for (String cell : row) {
            if (cell != null && !cell.trim().isEmpty()) return false;
        }
        return true;
    }

    /* ================= DOCX ================= */

    private static String readDocx(byte[] raw) throws IOException {
        Map<String, byte[]> entries = ZipSupport.unzip(raw, ZipSupport.setOf("word/document.xml"), ZipSupport.setOf(""));
        byte[] xml = entries.get("word/document.xml");
        if (xml == null) {
            throw new IOException("不是有效的 .docx（缺少 word/document.xml，可能是改了后缀的文件）。");
        }
        Document doc = XmlSupport.parse(xml);
        List<String> lines = new ArrayList<>();
        Element body = XmlSupport.firstChild(doc.getDocumentElement(), "body");
        collectDocx(body == null ? doc.getDocumentElement() : body, lines);
        StringBuilder out = new StringBuilder();
        int printed = 0;
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            if (printed >= DOCX_MAX_LINES) {
                out.append("\n…（仅显示前 ").append(DOCX_MAX_LINES).append(" 段）");
                break;
            }
            if (printed > 0) out.append('\n');
            out.append(cleanCell(line));
            printed++;
        }
        return out.toString();
    }

    /** 段落一行一条；表格一行一条，单元格用 " | " 连接。 */
    private static void collectDocx(Element parent, List<String> lines) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) n;
            String name = XmlSupport.localName(el);
            if ("p".equalsIgnoreCase(name)) {
                String text = docxText(el);
                if (!text.trim().isEmpty()) lines.add(text);
            } else if ("tbl".equalsIgnoreCase(name)) {
                for (Element tr : XmlSupport.collect(el, "tr")) {
                    StringBuilder row = new StringBuilder();
                    for (Element tc : XmlSupport.children(tr, "tc")) {
                        StringBuilder cell = new StringBuilder();
                        for (Element p : XmlSupport.collect(tc, "p")) {
                            String text = docxText(p).trim();
                            if (text.isEmpty()) continue;
                            if (cell.length() > 0) cell.append(' ');
                            cell.append(text);
                        }
                        if (row.length() > 0) row.append(" | ");
                        row.append(cell.toString().trim());
                    }
                    if (!row.toString().trim().isEmpty()) lines.add(row.toString());
                    if (lines.size() >= DOCX_MAX_LINES * 2) return;
                }
            } else if (!"sectPr".equalsIgnoreCase(name)) {
                collectDocx(el, lines);
            }
        }
    }

    private static String docxText(Element paragraph) {
        StringBuilder sb = new StringBuilder();
        appendDocxText(paragraph, sb);
        return sb.toString();
    }

    private static void appendDocxText(Element parent, StringBuilder sb) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String name = XmlSupport.localName(n);
            if ("t".equalsIgnoreCase(name)) {
                sb.append(n.getTextContent());
            } else if ("tab".equalsIgnoreCase(name)) {
                sb.append('\t');
            } else if ("br".equalsIgnoreCase(name) || "cr".equalsIgnoreCase(name)) {
                sb.append(' ');
            } else if ("pPr".equalsIgnoreCase(name) || "rPr".equalsIgnoreCase(name)
                    || "instrText".equalsIgnoreCase(name)) {
                continue;
            } else {
                appendDocxText((Element) n, sb);
            }
        }
    }

    /** 单格清洗：控制字符转空格、折叠 \r\n、去首尾空白，超长截断。 */
    static String cleanCell(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n') {
                sb.append(' ');
            } else if (ch == '\t' || ch == '\u00A0') {
                sb.append(' ');
            } else if (Character.isISOControl(ch)) {
                sb.append(' ');
            } else {
                sb.append(ch);
            }
            if (sb.length() > MAX_CELL_CHARS * 2) break;
        }
        String text = squeeze(sb.toString().trim());
        if (text.length() > MAX_CELL_CHARS) {
            text = text.substring(0, MAX_CELL_CHARS) + "…";
        }
        return text;
    }

    /** 把连续空格折成一个：表格里空列会带出一串空白，模型看这些没有信息量。 */
    private static String squeeze(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        boolean space = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == ' ') {
                if (!space) sb.append(' ');
                space = true;
            } else {
                sb.append(ch);
                space = false;
            }
        }
        return sb.toString();
    }
}