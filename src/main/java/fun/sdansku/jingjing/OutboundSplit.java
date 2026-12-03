package fun.sdansku.jingjing;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回复分割：把一段回答拆成 1~3 条短消息，模拟真人分条说话。
 *
 * 原则是「宁可少切，不可乱切」——切坏了比不切难看得多，所以：
 *  - 总长 &lt; 24 字不切（一句话没必要拆）
 *  - 总长 &gt; 60 字不切（长答案一次说完更清楚）
 *  - 含代码块 / 表格 / 多行结构化内容不切
 *  - 按句末标点切句，只有一句不切
 *  - 段数不超过 maxParts，多出来的句子并入相邻段
 *
 * 只处理文字回复：语音、表情、图片走各自通道，不经过这里。
 */
final class OutboundSplit {

    private static final int MIN_TOTAL = 16;
    private static final int MAX_TOTAL = 60;
    private static final int MAX_PARTS_HARD = 3;

    /** 句末标点结尾的一段；最后允许没有标点收尾。 */
    private static final Pattern SENTENCE =
            Pattern.compile("[^。！？!?…~\\n]+[。！？!?…~]+|[^。！？!?…~\\n]+$");

    /**
     * 逗号/分号级分句。模型经常把一整段话用一个句号收尾、中间全是逗号，
     * 只按句末切就永远只有一句——这种情况退到这里，才切得动。
     */
    private static final Pattern CLAUSE =
            Pattern.compile("[^。！？!?…~，,；;\\n]+[。！？!?…~，,；;]*");

    /** 退化到逗号切分的最低长度：太短的句子硬拆会显得碎。 */
    private static final int CLAUSE_MIN_TOTAL = 20;

    private OutboundSplit() {}

    /** 按设置切分。开关关闭或参数异常时返回单元素列表。 */
    static List<String> split(String text, SharedPreferences p) {
        if (text == null) return Collections.emptyList();
        String t = text.trim();
        if (t.isEmpty()) return Collections.singletonList(t);

        boolean on = p == null || p.getBoolean("wechat_split_reply", true);
        if (!on) return one(t);

        int max = MAX_PARTS_HARD;
        if (p != null) {
            max = p.getInt("wechat_split_max", MAX_PARTS_HARD);
            if (max < 1) max = 1;
            if (max > MAX_PARTS_HARD) max = MAX_PARTS_HARD;
        }
        return split(t, max);
    }

    static List<String> split(String text, int maxParts) {
        if (text == null) return Collections.emptyList();
        String t = text.trim();
        if (t.isEmpty()) return Collections.singletonList(t);
        if (maxParts <= 1) return one(t);
        // 短回复整条发（33 字拆成 3 条是最伤体验的）；
        // 40~90 字最多两段，90 字以上最多三段；超过 600 字整条发，免得刷屏。
        if (t.length() < 60) return one(t);
        if (t.length() > 600) return one(t);
        int capParts = t.length() < 120 ? 2 : MAX_PARTS_HARD;
        if (maxParts > capParts) maxParts = capParts;
        if (looksStructured(t)) return one(t);

        List<String> sentences = sentences(t, SENTENCE);
        if (sentences.size() < 2 && t.length() >= CLAUSE_MIN_TOTAL) {
            // 只有一句、但长度够：说明整段话是逗号串起来的，退到分句级
            List<String> clauses = sentences(t, CLAUSE);
            if (clauses.size() >= 2) sentences = clauses;
        }
        if (sentences.size() < 2) return one(t);

        int n = Math.min(maxParts, sentences.size());
        if (n <= 1) return one(t);

        int total = 0;
        for (String s : sentences) total += s.length();
        int target = Math.max(1, (int) Math.ceil((double) total / n));

        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < sentences.size(); i++) {
            int leftSent = sentences.size() - i;
            int leftParts = n - parts.size();
            // 剩下的句子刚好够每段一句时，不再提前断句，避免最后一段被撑爆
            boolean mustSplit = cur.length() > 0 && (cur.length() >= target || leftSent < leftParts);
            if (mustSplit) {
                parts.add(tidy(cur.toString()));
                cur.setLength(0);
            }
            cur.append(sentences.get(i));
        }
        if (cur.length() > 0) parts.add(tidy(cur.toString()));

        // 贪心偶尔会多出一段，从尾部往前合并，保证不超过 n
        while (parts.size() > n) {
            int last = parts.size() - 1;
            parts.set(last - 1, parts.get(last - 1) + parts.get(last));
            parts.remove(last);
        }

        // 太碎的段并进相邻段：别发出「嗯。」「好。」这种单字气泡
        for (int i = parts.size() - 1; i > 0; i--) {
            if (parts.get(i).length() < 3) {
                parts.set(i - 1, parts.get(i - 1) + parts.get(i));
                parts.remove(i);
            }
        }
        if (parts.size() > 1 && parts.get(0).length() < 3) {
            parts.set(1, parts.get(0) + parts.get(1));
            parts.remove(0);
        }

        parts.removeIf(String::isEmpty);
        return parts.size() <= 1 ? one(t) : parts;
    }

    /** 分条之间的停顿：300~700ms，太快像刷屏，太慢像掉线。 */
    static long gapMs() {
        return 300L + ThreadLocalRandom.current().nextLong(400L);
    }

    private static List<String> one(String t) {
        List<String> l = new ArrayList<>(1);
        l.add(t);
        return l;
    }

    /** 结构化内容（代码、表格、列表、多行）不适合拆成闲聊气泡。 */
    private static boolean looksStructured(String t) {
        if (t.contains("```")) return true;
        if (t.startsWith("|") || t.contains("\n|")) return true;
        if (t.contains("\n- ") || t.contains("\n* ") || t.contains("\n1. ")) return true;
        int lines = 1;
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) == '\n') lines++;
        return lines >= 3;
    }

    private static List<String> sentences(String t, Pattern pattern) {
        List<String> out = new ArrayList<>();
        Matcher m = pattern.matcher(t);
        while (m.find()) {
            String s = m.group().trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /** 段尾的逗号/分号去掉：分条发出的气泡不该以「，」收尾。 */
    private static String tidy(String s) {
        String r = s.trim();
        while (r.length() > 1) {
            char c = r.charAt(r.length() - 1);
            if (c == '，' || c == ',' || c == '；' || c == ';' || c == '、') {
                r = r.substring(0, r.length() - 1).trim();
            } else {
                break;
            }
        }
        return r;
    }
}
