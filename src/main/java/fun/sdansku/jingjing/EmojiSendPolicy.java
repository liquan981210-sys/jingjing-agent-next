package fun.sdansku.jingjing;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * 「这一轮要不要发表情」的判定。
 *
 * 抽成纯逻辑是为了能脱离 Android 单测：概率、候选合并、随机挑选都不碰系统 API。
 *
 * 规则：
 *  - 每轮回复只掷一次骰子；命中才可能发一张（不会连发）
 *  - 候选池 = 已批准 md5 ∪ 表情库里**有缩略图**的条目；去重、只保留合法 md5
 *  - 池子为空时即使命中也不发（没东西可发，不编造）
 *  - 概率 0 = 从不发；100 = 每轮都发
 */
final class EmojiSendPolicy {

    static final int DEFAULT_CHANCE = 40;
    static final int MAX_POOL = 24;

    private EmojiSendPolicy() {}

    /** 规范化为 0–100。 */
    static int clampChance(int raw) {
        return raw < 0 ? 0 : (raw > 100 ? 100 : raw);
    }

    /**
     * 掷骰。chance<=0 恒 false，chance>=100 恒 true（且不消耗随机数，便于复现）。
     */
    static boolean roll(int chance, Random random) {
        int c = clampChance(chance);
        if (c <= 0) return false;
        if (c >= 100) return true;
        return random.nextInt(100) < c;
    }

    /**
     * 合并候选池：先已批准（人工挑过的更可信），再库里现有；去重、最多 MAX_POOL 条。
     * 允许传入 null。
     */
    static List<String> mergePool(List<String> approved, List<String> library) {
        Set<String> out = new LinkedHashSet<>();
        addAll(out, approved);
        addAll(out, library);
        List<String> list = new ArrayList<>(out);
        return list.size() > MAX_POOL ? new ArrayList<>(list.subList(0, MAX_POOL)) : list;
    }

    private static void addAll(Set<String> out, List<String> src) {
        if (src == null) return;
        for (String s : src) {
            if (out.size() >= MAX_POOL) return;
            if (!EmojiLibrary.validMd5(s)) continue;
            out.add(s.trim().toLowerCase(Locale.ROOT));
        }
    }

    /** 逗号/空格分隔的批准串 → 列表。 */
    static List<String> splitApproved(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String part : raw.split("[\\s,，]+")) {
            if (!part.trim().isEmpty()) out.add(part.trim());
        }
        return out;
    }

    /** 命中的池子交给模型时用的字符串（给它挑）。 */
    static String poolHint(List<String> pool) {
        if (pool == null || pool.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String md5 : pool) {
            if (sb.length() > 0) sb.append(',');
            sb.append(md5);
        }
        return sb.toString();
    }

    /** 随机挑一个；池子空返回 null。 */
    static String pick(List<String> pool, Random random) {
        if (pool == null || pool.isEmpty()) return null;
        return pool.get(random.nextInt(pool.size()));
    }

    /** 调试用的一行摘要。 */
    static String describe(boolean debug, int chance, boolean hit, int poolSize,
                           boolean modelSent, boolean fallbackSent) {
        if (!debug) return "";
        return "emoji_roll chance=" + chance + " hit=" + hit + " pool=" + poolSize
                + " modelSent=" + modelSent + " fallback=" + fallbackSent;
    }
}