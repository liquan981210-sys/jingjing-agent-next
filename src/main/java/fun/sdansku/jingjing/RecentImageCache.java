package fun.sdansku.jingjing;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 群聊「最近一张图」缓存。
 *
 * 为什么需要：群里图片和 @ 是两条消息，而且图片要先从 CDN 下载解码，
 * 实测比 @ 文本晚 7 秒才到服务侧；图片帧本身又因为「没被 @」被丢弃。
 * 结果就是被 @ 问「评价这张图」时，模型手里根本没有图。
 *
 * 规则（保守）：
 *  - 只缓存**已通过白名单**的会话（调用方保证），按 talker 隔离
 *  - 每会话只留最近 1 张，超过 TTL 作废
 *  - 单图有上限，超了不收
 *  - 取用不移除：TTL 内多次追问同一张图仍可用
 */
final class RecentImageCache {

    /** 图片解码慢，给足窗口；超过这个时间就不再认为是"刚发的那张"。 */
    static final long TTL_MS = 120_000L;
    static final int MAX_SESSIONS = 8;
    static final int MAX_B64_CHARS = 2_000_000;

    static final class Cached {
        final String sender;
        final String b64;
        final String mime;
        final long at;
        Cached(String sender, String b64, String mime, long at) {
            this.sender = sender == null ? "" : sender;
            this.b64 = b64;
            this.mime = mime;
            this.at = at;
        }
    }

    private static final Map<String, Cached> CACHE = new LinkedHashMap<String, Cached>(8, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > MAX_SESSIONS;
        }
    };

    private RecentImageCache() {}

    static boolean acceptable(String b64, String mime) {
        if (b64 == null || b64.length() < 64 || b64.length() > MAX_B64_CHARS) return false;
        return "image/jpeg".equals(mime) || "image/png".equals(mime);
    }

    static void put(String talker, String sender, String b64, String mime, long nowMs) {
        if (talker == null || talker.isEmpty()) return;
        if (!acceptable(b64, mime)) return;
        synchronized (CACHE) {
            CACHE.put(talker, new Cached(sender, b64, mime, nowMs));
        }
    }

    /**
     * 取该会话 TTL 内、且属于同一个发送者的最近一张图；
     * 发送者对不上绝不跨人塞图（防 A 发的图被 B 的话吃进去）。
     */
    static Cached peek(String talker, String sender, long nowMs) {
        if (talker == null) return null;
        synchronized (CACHE) {
            Cached e = CACHE.get(talker);
            if (e == null) return null;
            if (nowMs - e.at > TTL_MS) {
                CACHE.remove(talker);
                return null;
            }
            String reqSender = sender == null ? "" : sender;
            if (!e.sender.isEmpty() && !reqSender.isEmpty() && !e.sender.equals(reqSender)) {
                return null;
            }
            if (!e.sender.isEmpty() && reqSender.isEmpty()) {
                return null;
            }
            return e;
        }
    }

    /** talker -> 最近一次「图在路上」的时间 */
    private static final Map<String, Long> PENDING = new LinkedHashMap<String, Long>(8, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_SESSIONS;
        }
    };

    static void markPending(String talker, long nowMs) {
        if (talker == null || talker.isEmpty()) return;
        synchronized (PENDING) { PENDING.put(talker, nowMs); }
    }

    /** 该会话 windowMs 内是否报过「图在路上」。 */
    static boolean hasPending(String talker, long nowMs, long windowMs) {
        if (talker == null) return false;
        synchronized (PENDING) {
            Long at = PENDING.get(talker);
            if (at == null) return false;
            if (nowMs - at > windowMs) { PENDING.remove(talker); return false; }
            return true;
        }
    }

    static void clearPending(String talker) {
        if (talker == null) return;
        synchronized (PENDING) { PENDING.remove(talker); }
    }

    static void clear(String talker) {
        if (talker == null) return;
        synchronized (CACHE) { CACHE.remove(talker); }
    }

    static void clearAll() {
        synchronized (CACHE) { CACHE.clear(); }
    }

    static int size() {
        synchronized (CACHE) { return CACHE.size(); }
    }

    /** 调试/日志用：命中时报告距今多久（只统计同发送者的）。 */
    static long ageOf(String talker, String sender, long nowMs) {
        Cached e = peek(talker, sender, nowMs);
        return e == null ? -1L : nowMs - e.at;
    }
}