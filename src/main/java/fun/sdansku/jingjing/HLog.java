package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import de.robv.android.xposed.XposedBridge;
import java.util.HashMap;

/**
 * 微信进程内统一日志：级别过滤 + 60 秒同文本去重 + 每分钟限流，避免刷爆 LSPosed 日志分片。
 * level: 0=DEBUG, 1=INFO, 2=WARN（默认）, 3=ERROR, 4=OFF。
 */
final class HLog {

    private static final long DEDUP_MS = 60_000L;
    private static final int BUDGET_PER_MIN = 60;
    private static volatile int level = 2;
    private static final HashMap<String, Long> SEEN = new HashMap<>();
    private static long windowStart = 0L;
    private static int windowCount = 0;

    private HLog() {}

    static void bind(SharedPreferences p) {
        level = p == null ? 2 : p.getInt("wechat_log_level", 2);
    }

    static boolean isDebug() {
        return level <= 0;
    }

    static void d(String tag, String msg) { emit(0, tag, msg); }
    static void i(String tag, String msg) { emit(1, tag, msg); }
    static void w(String tag, String msg) { emit(2, tag, msg); }
    static void e(String tag, String msg) { emit(3, tag, msg); }

    private static void emit(int lv, String tag, String msg) {
        if (lv < level || msg == null) return;
        long now = System.currentTimeMillis();
        synchronized (SEEN) {
            String key = tag + '|' + msg;
            Long last = SEEN.get(key);
            if (last != null && now - last < DEDUP_MS) return;
            if (SEEN.size() > 256) SEEN.clear();
            SEEN.put(key, now);
            if (now - windowStart > 60_000L) {
                windowStart = now;
                windowCount = 0;
            }
            if (++windowCount > BUDGET_PER_MIN) return;
        }
        XposedBridge.log("鲸鲸[" + tag + "]: " + msg);
    }
}
