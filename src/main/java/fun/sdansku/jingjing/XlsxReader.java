package fun.sdansku.jingjing;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * .xlsx 正文抽取：workbook → rels → 各工作表，共享字符串按索引还原。
 *
 * 从 {@link DocTools} 拆出来是因为 OOXML 表格的读法自成一套（关系表、共享字符串、单元格类型），
 * 与纯文本、CSV、docx 没有交集。压缩包读取交给 {@link ZipSupport}，单格清洗复用 DocTools。
 */
final class XlsxReader {
    /** 每个工作表最多显示的正文行数。 */
    private static final int SHEET_MAX_ROWS = 60;
    /** 每个工作表最多显示的列数。 */
    private static final int SHEET_MAX_COLS = 30;
    /** 扫描时的行数上限，防止畸形文件拖长耗时。 */
    private static final int SHEET_SCAN_ROWS = 2_000;

    /** 工具类不创建实例。 */
    private XlsxReader() {}

    

    static String readXlsx(byte[] raw) throws IOException {
        Map<String, byte[]> entries = ZipSupport.unzip(raw,
                ZipSupport.setOf("xl/workbook.xml", "xl/sharedstrings.xml", "xl/_rels/workbook.xml.rels"),
                ZipSupport.setOf("xl/worksheets/"));

        byte[] workbookXml = entries.get("xl/workbook.xml");
        if (workbookXml == null) {
            throw new IOException("不是有效的 .xlsx（缺少 xl/workbook.xml，可能是改了后缀的文件）。");
        }

        List<String> shared = readSharedStrings(entries.get("xl/sharedstrings.xml"));
        Map<String, String> rels = readRels(entries.get("xl/_rels/workbook.xml.rels"));
        List<SheetRef> sheets = readSheetRefs(workbookXml);

        if (sheets.isEmpty()) {
            throw new IOException("工作簿里没有工作表。");
        }

        StringBuilder out = new StringBuilder();
        int used = 0;
        // 一个商单级别的表格不会有几十个 sheet，最多看 20 个，防止畸形文件拖长耗时
        for (int i = 0; i < sheets.size() && i < 20; i++) {
            SheetRef ref = sheets.get(i);
            byte[] sheetXml = null;
            String path = rels.get(ref.relId);
            if (path != null) sheetXml = entries.get(path);
            if (sheetXml == null) {
                // rels 缺失或 Target 写歪了：按 workbook 里的先后顺序退回 sheetN.xml
                sheetXml = entries.get("xl/worksheets/sheet" + (i + 1) + ".xml");
            }
            if (sheetXml == null) continue;

            List<List<String>> rows = readSheetRows(sheetXml, shared);
            if (rows.isEmpty()) continue;
            if (used > 0) out.append("\n\n");
            out.append("[工作表: ").append(ref.name.isEmpty() ? "Sheet" + (i + 1) : ref.name).append(']');
            int printedRows = 0;
            for (List<String> row : rows) {
                if (printedRows >= SHEET_MAX_ROWS) {
                    out.append("\n…（该表仅显示前 ").append(SHEET_MAX_ROWS).append(" 行）");
                    break;
                }
                StringBuilder line = new StringBuilder();
                int cells = Math.min(row.size(), SHEET_MAX_COLS);
                for (int c = 0; c < cells; c++) {
                    String cell = DocTools.cleanCell(row.get(c));
                    if (c > 0) line.append(" | ");
                    line.append(cell);
                }
                String value = line.toString().trim();
                if (value.isEmpty()) continue;
                out.append('\n').append(value);
                printedRows++;
            }
            used++;
        }
        return out.toString();
    }

    static final class SheetRef {
        final String name;
        final String relId;

        SheetRef(String name, String relId) {
            this.name = name;
            this.relId = relId;
        }
    }

    static List<String> readSharedStrings(byte[] xml) throws IOException {
        List<String> list = new ArrayList<>();
        if (xml == null) return list;
        Document doc = XmlSupport.parse(xml);
        for (Element si : XmlSupport.collect(doc.getDocumentElement(), "si")) {
            StringBuilder sb = new StringBuilder();
            appendSharedText(si, sb);
            list.add(sb.toString());
        }
        return list;
    }

    /** <si> 里所有 <t> 拼接；<rPh> 是日文注音，跳过，不然会重复一遍读音。 */
    private static void appendSharedText(Element el, StringBuilder sb) {
        for (Node n = el.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String name = XmlSupport.localName(n);
            if ("rPh".equalsIgnoreCase(name)) continue;
            if ("t".equalsIgnoreCase(name)) {
                sb.append(n.getTextContent());
            } else {
                appendSharedText((Element) n, sb);
            }
        }
    }

    static List<SheetRef> readSheetRefs(byte[] workbookXml) throws IOException {
        Document doc = XmlSupport.parse(workbookXml);
        List<SheetRef> refs = new ArrayList<>();
        for (Element sheet : XmlSupport.collect(doc.getDocumentElement(), "sheet")) {
            String name = XmlSupport.attr(sheet, "name");
            String relId = XmlSupport.attr(sheet, "id");
            refs.add(new SheetRef(name == null ? "" : name, relId == null ? "" : relId));
        }
        return refs;
    }

    /** r:id -> xl/worksheets/sheetN.xml（统一小写、去 ./ 与 ../）。 */
    static Map<String, String> readRels(byte[] relsXml) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        if (relsXml == null) return map;
        Document doc = XmlSupport.parse(relsXml);
        for (Element rel : XmlSupport.collect(doc.getDocumentElement(), "Relationship")) {
            String id = XmlSupport.attr(rel, "Id");
            String target = XmlSupport.attr(rel, "Target");
            if (id == null || target == null) continue;
            map.put(id, normalizePart("xl/", target));
        }
        return map;
    }

    static String normalizePart(String base, String target) {
        String t = target.replace('\\', '/');
        if (t.startsWith("/")) {
            t = t.substring(1);
        } else {
            t = base + t;
        }
        List<String> parts = new ArrayList<>();
        for (String part : t.split("/")) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
                continue;
            }
            parts.add(part);
        }
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * 读一个 worksheet：按 <c r="B1"> 的列字母定位，空格补齐；t="s" 查共享字符串，
     * t="inlineStr" 取 <is><t>，其余取 <v>。整行全空就跳过（空行定位即靠 r 号 + 是否全空）。
     */
    static List<List<String>> readSheetRows(byte[] sheetXml, List<String> shared) throws IOException {
        Document doc = XmlSupport.parse(sheetXml);
        List<Element> rowElements = XmlSupport.collect(doc.getDocumentElement(), "row");
        List<List<String>> rows = new ArrayList<>();
        int scanned = 0;
        for (Element rowEl : rowElements) {
            // 多留一行，才能判断是否还有第 61 行、需要打截断标记。
            if (scanned++ >= SHEET_SCAN_ROWS || rows.size() > SHEET_MAX_ROWS) break;
            List<String> cells = new ArrayList<>();
            boolean any = false;
            int lastCol = -1;
            for (Element cellEl : XmlSupport.children(rowEl, "c")) {
                String ref = XmlSupport.attr(cellEl, "r");
                int col = ref == null ? lastCol + 1 : columnIndex(ref);
                if (col < 0) col = lastCol + 1;
                lastCol = col;
                if (col >= SHEET_MAX_COLS) continue;
                String value = cellValue(cellEl, XmlSupport.attr(cellEl, "t"), shared);
                while (cells.size() < col) cells.add("");
                if (cells.size() == col) cells.add(value);
                else cells.set(col, value);
                if (!value.trim().isEmpty()) any = true;
            }
            if (!any) continue;
            rows.add(cells);
        }
        return rows;
    }

    static String cellValue(Element cellEl, String type, List<String> shared) {
        String t = type == null ? "n" : type.toLowerCase(Locale.ROOT);
        if ("s".equals(t)) {
            String v = XmlSupport.textOf(cellEl, "v");
            try {
                int idx = Integer.parseInt(v.trim());
                return idx >= 0 && idx < shared.size() ? shared.get(idx) : "";
            } catch (RuntimeException e) {
                return v;
            }
        }
        if ("inlinestr".equals(t)) {
            Element is = XmlSupport.firstChild(cellEl, "is");
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            for (Element tEl : XmlSupport.collect(is, "t")) sb.append(tEl.getTextContent());
            return sb.toString();
        }
        if ("b".equals(t)) {
            String v = XmlSupport.textOf(cellEl, "v").trim();
            return "1".equals(v) ? "TRUE" : "0".equals(v) ? "FALSE" : v;
        }
        return XmlSupport.textOf(cellEl, "v");
    }

    /** "AB12" -> 27（0 基）。 */
    static int columnIndex(String ref) {
        int col = 0;
        boolean seen = false;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                col = col * 26 + (ch - 'A' + 1);
                seen = true;
            } else if (ch >= 'a' && ch <= 'z') {
                col = col * 26 + (ch - 'a' + 1);
                seen = true;
            } else {
                break;
            }
        }
        return seen ? col - 1 : -1;
    }

}
