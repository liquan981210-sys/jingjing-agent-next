package fun.sdansku.jingjing;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 文本解码：按 BOM 与严格 UTF-8 试解，失败再退到 GB18030。
 *
 * 从 {@link DocTools} 拆出来是因为这一套只回答「这串字节是什么编码、解出来是什么」，
 * 不关心文件类型，也不参与表格或文档结构解析。
 *
 * 为什么要这么绕：Excel 导出的中文 CSV 常见 GBK/GB18030，直接按 UTF-8 解会得到一堆乱码，
 * 而「严格解 + 检查替换字符」比猜编码表更可靠。
 */
final class TextDecoding {
    /** 工具类不创建实例。 */
    private TextDecoding() {}

    /** 按 BOM 与编码嗅探解出文本。 */
    static String decodeText(byte[] raw /* 原始字节 */) {
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            String text = decodeStrict(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
            return text != null ? text : decodeLoose(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            return decodeLoose(raw, 2, raw.length - 2, charset("UTF-16LE", StandardCharsets.UTF_8));
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
            return decodeLoose(raw, 2, raw.length - 2, charset("UTF-16BE", StandardCharsets.UTF_8));
        }
        String utf8 /* 严格 UTF-8 试探结果 */ = decodeStrict(raw, 0, raw.length, StandardCharsets.UTF_8);
        if (utf8 != null && utf8.indexOf('\uFFFD') < 0) return utf8;
        return decodeLoose(raw, 0, raw.length, gb18030());
    }

    /** 严格解码：遇到非法字节返回 null，而不是塞替换字符。 */
    static String decodeStrict(byte[] bytes /* 源字节 */, int offset /* 起点 */,
                               int length /* 长度 */, Charset charset /* 编码 */) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** 宽松解码：先严格试，失败再用替换字符，最后按 Latin-1 兜底保证不抛。 */
    static String decodeLoose(byte[] bytes /* 源字节 */, int offset /* 起点 */,
                              int length /* 长度 */, Charset charset /* 编码 */) {
        String text = decodeStrict(bytes, offset, length, charset);
        if (text != null) return text;
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, offset, length, StandardCharsets.ISO_8859_1);
        }
    }

    /** 按名字取编码，取不到用给定的兜底。 */
    private static Charset charset(String name /* 编码名 */, Charset fallback /* 兜底编码 */) {
        try {
            return Charset.forName(name);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** 中文文本的兜底编码：优先 GB18030，再退 GBK。 */
    private static Charset gb18030() {
        return charset("GB18030", charset("GBK", StandardCharsets.ISO_8859_1));
    }

    /** 把换行归一，并把除制表符以外的控制字符替换成空格。 */
    static String normalizeLines(String text /* 已解码文本 */) {
        String body = text.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '\n' || ch == '\t' || !Character.isISOControl(ch)) {
                out.append(ch);
            } else {
                // \r 已归一成 \n；其余控制字符（含 \u0000 与 \u00A0）一律变空格
                out.append(' ');
            }
        }
        return out.toString().trim();
    }
}