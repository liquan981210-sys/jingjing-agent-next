package fun.sdansku.jingjing;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 入站白名单：解析配置文本、判断某账号在某会话是否被允许。
 *
 * 从 {@link MessagePipeline} 拆出来是因为它是**唯一**的准入判定，
 * 收消息、生成回复、点按发送、外部大脑都要用同一套规则；集中一处后改规则只改这里。
 */
final class InboundWhitelist {
    /** 白名单解析结果缓存；配置原文一变就重建。 */
    private static volatile AllowedEntries cachedAllowed;

    private static final class AllowedEntries {
        final String source;
        final Set<String> entries;

        AllowedEntries(String source, Set<String> entries) {
            this.source = source;
            this.entries = entries;
        }
    }

    /** 解析白名单并缓存；配置原文一变就重建，因此改配置立刻生效。 */
    static Set<String> allowedEntries(String raw) {
        String source = raw == null ? "" : raw;
        AllowedEntries current = cachedAllowed;
        if (current != null && current.source.equals(source)) return current.entries;
        synchronized (InboundWhitelist.class) {
            current = cachedAllowed;
            if (current != null && current.source.equals(source)) return current.entries;
            Set<String> parsed = new HashSet<>();
            String trimmed = source.trim();
            if (!trimmed.isEmpty()) {
                Collections.addAll(parsed, trimmed.split("[\\s,，]+"));
            }
            Set<String> result = Collections.unmodifiableSet(parsed);
            cachedAllowed = new AllowedEntries(source, result);
            return result;
        }
    }

    static boolean allowHit(Set<String> set, String account, String talker) {
        if (set == null || talker == null) return false;
        if (account != null && !account.isEmpty() && set.contains(account + "|" + talker)) return true;
        for (String e : set) {
            // A bare talker is the explicit cross-account rule; account-scoped entries
            // must match the exact account and talker in the check above.
            if (e != null && e.equals(talker)) return true;
        }
        return false;
    }

}
