package fun.sdansku.jingjing;

import java.util.regex.Pattern;

/**
 * 出站清洗：把模型漏出来的内部标记剔掉。
 *
 * 起因：DeepSeek 在 tool_choice=none 时，偶尔会把内部的工具调用标记
 * （`<｜DSML｜ calls>...`）当成正文吐出来，直接发到微信就成了一串乱码。
 * 这里在发送前统一剥掉，剥完为空就返回空串，让调用方跳过发送。
 */
final class OutboundClean {

    private OutboundClean() {}

    // ｜DSML｜ 是 DeepSeek 的全角竖线标记；顺带兜住其它常见漏出形式
    private static final Pattern DSML_BLOCK =
            Pattern.compile("(?is)<[｜|]{1,2}\\s*DSML\\s*[｜|]{1,2}.*?(?:calls\\s*>|/\\s*calls\\s*>|$).*");
    private static final Pattern DSML_TAG =
            Pattern.compile("(?i)<[｜|/]{0,2}\\s*DSML\\s*[｜|/]{0,2}[^>]{0,80}>");
    private static final Pattern FUNC_BLOCK =
            Pattern.compile("(?is)<(?:function_calls?|tool_calls?|invoke)[^>]*>.*?</(?:function_calls?|tool_calls?|invoke)>");
    private static final Pattern LONE_TAG =
            Pattern.compile("(?i)</?(?:function_calls?|tool_calls?|invoke|antml:[a-z_]+)[^>]*>");

    /** 清洗并裁剪；返回空串表示这条不该发。 */
    static String clean(String text) {
        if (text == null) return "";
        String s = text;
        s = DSML_BLOCK.matcher(s).replaceAll(" ");
        s = FUNC_BLOCK.matcher(s).replaceAll(" ");
        s = DSML_TAG.matcher(s).replaceAll(" ");
        s = LONE_TAG.matcher(s).replaceAll(" ");
        s = s.replace("｜", "|");
        // 清完可能剩下一堆空白或残破尖括号
        s = s.replaceAll("(?m)^\\s*[<>|/]+\\s*$", " ");
        s = s.replaceAll("[ \\t]{2,}", " ");
        s = s.replaceAll("\\n{3,}", "\n\n");
        s = s.trim();
        // 只剩符号也算空
        if (s.replaceAll("[\\s\\p{Punct}<>|]", "").isEmpty()) return "";
        return s;
    }
}
