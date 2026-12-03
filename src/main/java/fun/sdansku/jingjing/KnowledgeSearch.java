package fun.sdansku.jingjing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Pure-Java, offline FAQ retrieval with a small synonym map and lexical fallback. */
final class KnowledgeSearch {
    static class Candidate {
        final long id;
        final String question;
        final String answer;

        Candidate(long id, String question, String answer) {
            this.id = id;
            this.question = question == null ? "" : question;
            this.answer = answer == null ? "" : answer;
        }
    }

    private static final String[][] TOPIC_CONCEPTS = {
            {"refund", "退款", "退费", "退錢", "退钱", "返款", "退回款項", "退回款项", "退還款", "退还款"},
            {"order", "訂單", "订单", "訂購", "订购", "下單", "下单", "購買", "购买"},
            {"shipping", "物流", "快遞", "快递", "配送", "發貨", "发货", "運送", "运送"},
            {"address", "收貨地址", "收货地址", "配送地址", "地址"},
            {"password", "密碼", "密码", "口令"},
            {"login", "登入", "登錄", "登录", "登陆"},
            {"invoice", "發票", "发票", "收據", "收据", "票據", "票据"},
            {"payment", "付款", "支付", "扣款", "付錢", "付钱"},
            {"account", "帳號", "账号", "帳戶", "账户"},
            {"wifi", "wifi", "wi-fi", "無線網路", "无线网络"},
            {"reservation", "預約", "预约", "訂位", "订位", "預訂", "预订"},
            {"delivery", "送達", "送达", "收件", "到貨", "到货"}
    };

    private static final String[][] INTENT_CONCEPTS = {
            {"lookup", "查詢", "查询", "查看", "查找", "搜尋", "搜索", "怎麼查", "怎么查"},
            {"change", "修改", "更改", "更新", "改一下"},
            {"cancel", "取消", "撤銷", "撤销", "作廢", "作废"},
            {"timing", "多久", "什麼時候", "什么时候", "何時", "何时", "幾天", "几天", "時間", "时间", "進度", "进度", "狀態", "状态", "週期", "周期"},
            {"problem", "不能", "無法", "无法", "不行", "失敗", "失败", "出錯", "出错"},
            {"reset", "重置", "找回", "忘記", "忘记"}
    };

    private KnowledgeSearch() {}

    /** Semantic matches lead; lexical hits fill any remaining places, including unrecognized synonyms. */
    static <T extends Candidate> List<T> retrieve(String query, List<T> candidates, int limit) {
        int cap = Math.max(0, limit);
        if (cap == 0 || candidates == null || candidates.isEmpty()) return Collections.emptyList();
        List<T> semantic = semantic(query, candidates, cap);
        List<T> lexical = keyword(query, candidates, cap);
        if (semantic.isEmpty()) return lexical;
        if (lexical.isEmpty()) return semantic;

        List<T> out = new ArrayList<>(cap);
        Set<Long> seen = new HashSet<>();
        for (T item : semantic) {
            if (out.size() >= cap) break;
            if (seen.add(item.id)) out.add(item);
        }
        for (T item : lexical) {
            if (out.size() >= cap) break;
            if (seen.add(item.id)) out.add(item);
        }
        return out;
    }

    /** Matches explicit local synonym groups; no network call or external model is used. */
    static <T extends Candidate> List<T> semantic(String query, List<T> candidates, int limit) {
        if (query == null || query.trim().isEmpty() || candidates == null || candidates.isEmpty()
                || limit <= 0) return Collections.emptyList();
        Set<String> queryTopics = concepts(query, TOPIC_CONCEPTS);
        Set<String> queryIntents = concepts(query, INTENT_CONCEPTS);
        if (queryTopics.isEmpty() && queryIntents.size() < 2) return Collections.emptyList();

        final List<Scored<T>> scored = new ArrayList<>();
        for (T item : candidates) {
            if (item == null) continue;
            Set<String> candidateTopics = concepts(item.question + " " + item.answer, TOPIC_CONCEPTS);
            Set<String> candidateIntents = concepts(item.question + " " + item.answer, INTENT_CONCEPTS);
            int topicMatches = intersectionSize(queryTopics, candidateTopics);
            int intentMatches = intersectionSize(queryIntents, candidateIntents);
            if (topicMatches == 0 && intentMatches < 2) continue;
            if (topicMatches > 0 && !queryIntents.isEmpty() && intentMatches == 0) continue;
            double score = topicMatches * 10.0 + intentMatches * 2.0;
            scored.add(new Scored<>(item, score));
        }
        Collections.sort(scored, new Comparator<Scored<T>>() {
            @Override public int compare(Scored<T> a, Scored<T> b) {
                int byScore = Double.compare(b.score, a.score);
                return byScore != 0 ? byScore : Long.compare(b.item.id, a.item.id);
            }
        });
        List<T> out = new ArrayList<>(Math.min(limit, scored.size()));
        for (int i = 0; i < scored.size() && out.size() < limit; i++) out.add(scored.get(i).item);
        return out;
    }

    /** Conservative token overlap; CJK bigrams and whole Latin words are both supported. */
    static <T extends Candidate> List<T> keyword(String query, List<T> candidates, int limit) {
        if (query == null || query.trim().isEmpty() || candidates == null || candidates.isEmpty()
                || limit <= 0) return Collections.emptyList();
        String phrase = normalize(query);
        if (phrase.length() < 2) return Collections.emptyList();
        List<String> queryTokens = tokens(query);
        if (queryTokens.isEmpty()) return Collections.emptyList();

        final List<Scored<T>> scored = new ArrayList<>();
        for (T item : candidates) {
            if (item == null) continue;
            String question = normalize(item.question);
            String answer = normalize(item.answer);
            boolean phraseInQuestion = question.contains(phrase);
            boolean phraseInAnswer = answer.contains(phrase);
            List<String> questionTokens = tokens(item.question);
            List<String> answerTokens = tokens(item.answer);
            int questionMatches = 0;
            int answerMatches = 0;
            for (String token : queryTokens) {
                if (questionTokens.contains(token)) questionMatches++;
                else if (answerTokens.contains(token)) answerMatches++;
            }
            int matches = questionMatches + answerMatches;
            int minimumMatches = Math.max(1, (queryTokens.size() + 1) / 2);
            if (!phraseInQuestion && !phraseInAnswer && matches < minimumMatches) continue;

            double score;
            if (phraseInQuestion) score = 1000 + question.length() / 1000.0;
            else if (phraseInAnswer) score = 500 + answer.length() / 1000.0;
            else score = questionMatches * 5.0 + answerMatches * 2.0
                    + (double) matches / queryTokens.size();
            if (!phraseInQuestion && !phraseInAnswer && score < 4.0) continue;
            scored.add(new Scored<>(item, score));
        }
        Collections.sort(scored, new Comparator<Scored<T>>() {
            @Override public int compare(Scored<T> a, Scored<T> b) {
                int byScore = Double.compare(b.score, a.score);
                return byScore != 0 ? byScore : Long.compare(b.item.id, a.item.id);
            }
        });
        List<T> out = new ArrayList<>(Math.min(limit, scored.size()));
        for (int i = 0; i < scored.size() && out.size() < limit; i++) out.add(scored.get(i).item);
        return out;
    }

    static String sourceLabel(Candidate item) {
        if (item == null) return "本地知识库";
        return "本地知识库 #" + item.id + "（" + oneLine(item.question, 180) + "）";
    }

    private static Set<String> concepts(String text, String[][] groups) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        Set<String> found = new LinkedHashSet<>();
        for (String[] group : groups) {
            for (int i = 1; i < group.length; i++) {
                if (lower.contains(group[i].toLowerCase(Locale.ROOT))) {
                    found.add(group[0]);
                    break;
                }
            }
        }
        return found;
    }

    private static int intersectionSize(Set<String> a, Set<String> b) {
        int count = 0;
        for (String value : a) if (b.contains(value)) count++;
        return count;
    }

    private static List<String> tokens(String text) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (isCjk(ch)) {
                flushLatin(latin, out);
                cjk.append(ch);
            } else if (Character.isLetterOrDigit(ch)) {
                flushCjk(cjk, out);
                latin.append(ch);
            } else {
                flushLatin(latin, out);
                flushCjk(cjk, out);
            }
        }
        flushLatin(latin, out);
        flushCjk(cjk, out);
        return new ArrayList<>(out);
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeScript script = Character.UnicodeScript.of(ch);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL
                || script == Character.UnicodeScript.BOPOMOFO;
    }

    private static void flushLatin(StringBuilder token, Set<String> out) {
        if (token.length() >= 2) out.add(token.toString());
        token.setLength(0);
    }

    private static void flushCjk(StringBuilder run, Set<String> out) {
        if (run.length() == 1) out.add(run.toString());
        for (int i = 0; i + 1 < run.length(); i++) out.add(run.substring(i, i + 2));
        run.setLength(0);
    }

    private static String normalize(String text) {
        if (text == null) return "";
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (Character.isLetterOrDigit(ch)) out.append(ch);
        }
        return out.toString();
    }

    private static String oneLine(String text, int cap) {
        String line = text == null ? "" : text.replace('\n', ' ').replace('\r', ' ').trim();
        if (line.length() <= cap) return line;
        int end = cap;
        if (Character.isHighSurrogate(line.charAt(end - 1)) && Character.isLowSurrogate(line.charAt(end))) end--;
        return line.substring(0, end);
    }

    private static final class Scored<T extends Candidate> {
        final T item;
        final double score;
        Scored(T item, double score) { this.item = item; this.score = score; }
    }
}
