package fun.sdansku.jingjing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Local keyword gate. A hit drops the text silently: nothing is echoed back to
 * the chat, because a "blocked" notice is itself noise in a group.
 *
 * The list comes from prefs (wechat_block_words, separated by spaces, commas or
 * 、). An empty value falls back to the built-in list; the literal "off" turns
 * the gate off entirely. The last parsed value is cached because the setting is
 * global and normally unchanged across messages.
 */
final class SafetyFilter {
    private static final String[] DEFAULT_WORDS = {
            "赌博", "博彩", "私彩", "洗钱", "刷单", "代开发票", "办证", "枪支",
            "毒品", "冰毒", "海洛因", "大麻", "色情", "裸聊", "传销", "诈骗",
            "高利贷", "约炮", "翻墙", "代购发票"
    };
    private static final int MIN_WORD = 2;
    private static final int MAX_WORD = 32;
    private static final int MAX_WORDS = 500;

    private static volatile ParsedWords cached;

    private SafetyFilter() {}

    private static final class ParsedWords {
        final String source;
        final List<String> words;

        ParsedWords(String source, List<String> words) {
            this.source = source;
            this.words = words;
        }
    }

    /** Parsed keyword list; empty only when the gate is switched off. */
    static List<String> words(String raw) {
        String source = raw == null ? "" : raw;
        ParsedWords current = cached;
        if (current != null && current.source.equals(source)) return current.words;
        synchronized (SafetyFilter.class) {
            current = cached;
            if (current != null && current.source.equals(source)) return current.words;

            String trimmed = source.trim();
            boolean off = "off".equalsIgnoreCase(trimmed);
            LinkedHashSet<String> unique = new LinkedHashSet<>();
            if (!off && !trimmed.isEmpty()) {
                for (String part : trimmed.split("[\\s,，;；、]+")) {
                    String word = part.trim();
                    if (word.length() < MIN_WORD || word.length() > MAX_WORD) continue;
                    unique.add(word);
                    if (unique.size() >= MAX_WORDS) break;
                }
            }
            if (unique.isEmpty() && !off) {
                Collections.addAll(unique, DEFAULT_WORDS);
            }
            List<String> result = Collections.unmodifiableList(new ArrayList<>(unique));
            cached = new ParsedWords(source, result);
            return result;
        }
    }

    /** The first keyword found in the text, or null. Latin matches ignore case. */
    static String hit(List<String> words, String text) {
        if (words == null || words.isEmpty() || text == null || text.isEmpty()) return null;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        for (String word : words) {
            if (word.isEmpty()) continue;
            if (lower.contains(word.toLowerCase(java.util.Locale.ROOT))) return word;
        }
        return null;
    }
}
