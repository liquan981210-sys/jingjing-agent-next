package fun.sdansku.jingjing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 表情的「语境匹配」纯逻辑。
 *
 * 以前的做法是从 md5 池里随机挑一张，模型也只能看到 md5 列表，
 * 于是「开心的时候发个哭脸」这种事故纯靠运气。这里改成：
 *   1. 只在**有标签/描述**的表情里选（打过标的池子才有语义）
 *   2. 用当前这轮的话做中文 2-gram + 情绪词双向打分
 *   3. 分数并列时保持稳定顺序，最后由调用方决定要不要随机
 *
 * 不碰 Android API，可单测。
 */
final class EmojiSemantic {

    /** 一次最多交给模型几张候选，太多反而挑不准。 */
    static final int MAX_CANDIDATES = 10;

    /** 情绪 → 触发词。命中触发词时，标签里含该情绪的图加更多分。 */
    private static final String[][] MOODS = {
            {"开心", "笑", "哈哈", "开心", "高兴", "乐", "棒", "好耶", "喜欢", "可爱"},
            {"难过", "哭", "难过", "委屈", "唉", "伤心", "失落", "泪"},
            {"生气", "气", "烦", "怒", "滚", "讨厌", "无语", "白眼"},
            {"惊讶", "惊", "啊", "居然", "竟然", "什么", "震惊", "卧槽"},
            {"累", "累", "困", "睡", "躺", "疲惫", "摆烂", "麻"},
            {"害羞", "害羞", "脸红", "羞", "嗯嗯", "抱抱", "贴贴"},
    };

    private EmojiSemantic() {}

    /**
     * 给候选表情打分并排序，返回 md5 列表（最多 limit 张）。
     * items 为空、或全部没有标签时返回空列表 —— 调用方据此回退旧的随机池。
     */
    static List<String> rank(List<EmojiLibrary.Item> items, String context, int limit) {
        List<String> out = new ArrayList<>();
        if (items == null || items.isEmpty()) return out;
        final int max = limit <= 0 ? MAX_CANDIDATES : Math.min(limit, MAX_CANDIDATES);
        Set<String> grams = bigrams(context);
        Set<String> moodTags = moodsOf(context);
        ArrayList<double[]> scored = new ArrayList<>();
        ArrayList<String> md5s = new ArrayList<>();
        for (EmojiLibrary.Item item : items) {
            if (item == null || !EmojiLibrary.validMd5(item.md5)) continue;
            String label = ((item.tags == null ? "" : item.tags) + " "
                    + (item.desc == null ? "" : item.desc) + " "
                    + (item.name == null ? "" : item.name)).toLowerCase(Locale.ROOT);
            if (label.trim().isEmpty()) continue;
            double score = 0;
            // 标签词直接出现在这句话里：最强信号
            for (String token : label.split("[\\s,，、;；|/]+")) {
                String t = token.trim();
                if (t.length() < 2 || t.length() > 12) continue;
                if (context != null && context.contains(t)) score += 3.0;
            }
            // 情绪档位匹配
            for (String mood : moodTags) {
                if (label.contains(mood)) score += 4.0;
            }
            // 2-gram 重合（弱信号，兜底相似度）
            int hits = 0;
            for (String g : grams) {
                if (label.contains(g)) hits++;
            }
            score += Math.min(hits, 8) * 0.5;
            if (score <= 0) continue;
            scored.add(new double[]{score, md5s.size()});
            md5s.add(item.md5);
        }
        if (scored.isEmpty()) return out;
        Collections.sort(scored, new Comparator<double[]>() {
            @Override public int compare(double[] a, double[] b) {
                int byScore = Double.compare(b[0], a[0]);
                if (byScore != 0) return byScore;
                return Double.compare(a[1], b[1]);
            }
        });
        for (int i = 0; i < scored.size() && out.size() < max; i++) {
            out.add(md5s.get((int) scored.get(i)[1]));
        }
        return out;
    }

    /** 中文 2-gram；英文/数字按整词。 */
    static Set<String> bigrams(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        String s = text.replaceAll("[\\s\\p{Punct}]+", " ").trim();
        if (s.isEmpty()) return out;
        for (String part : s.split(" ")) {
            if (part.isEmpty()) continue;
            if (part.length() == 1) {
                out.add(part);
                continue;
            }
            for (int i = 0; i + 2 <= part.length(); i++) {
                out.add(part.substring(i, i + 2));
                if (out.size() >= 200) return out;
            }
        }
        return out;
    }

    /** 这句话命中哪些情绪档。 */
    static Set<String> moodsOf(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        for (String[] mood : MOODS) {
            String name = mood[0];
            for (int i = 1; i < mood.length; i++) {
                if (mood[i].length() < 2) continue; // 单字情绪词误命中率太高，只认 2 字以上
                if (text.contains(mood[i])) {
                    out.add(name);
                    break;
                }
            }
        }
        return out;
    }
}
