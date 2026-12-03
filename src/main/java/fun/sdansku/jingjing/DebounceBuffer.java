package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 消息防抖合并：同一个会话里连发几条，等一小会儿合成一批，只跑一次模型。
 *
 * 为什么值得做：
 *  - 连发三句会触发三次完整模型调用，每次只看得到一部分上下文
 *  - 回复也会变成三条各自为政的话，不像人在接话
 *
 * 规则：
 *  - 按 (account, talker) 分桶，每条新消息把定时器往后推 quiet
 *  - 但整批最多等 maxWait，到点强制放行
 *  - off 模式不缓冲，立刻走
 *  - 语音不经过这里（一个 wav 只能对应一句话），由调用方分流
 *
 * 线程模型：submit 在桥线程，flush 在单线程定时器里，桶操作全部 synchronized。
 */
final class DebounceBuffer {

    private static final String TAG = BridgeServer.TAG;

    /** 被 @ / 点名时最多等这么久。 */
    private static final int URGENT_MS = 1000;

    interface Flush {
        void onFlush(Batch batch);
    }

    /** 一条待合并的消息。只保留合并需要的字段。 */
    static final class Item {
        final String id;
        final String talker;
        final String sender;
        final String body;
        final String imageData;
        final boolean waitRecentImage;
        final long inboxId;
        /** 被 @ / 点名：窗口压到 1 秒，不能让人等着。 */
        final boolean urgent;

        Item(String id, String talker, String sender, String body, String imageData,
             boolean waitRecentImage, long inboxId, boolean urgent) {
            this.id = id;
            this.talker = talker;
            this.sender = sender;
            this.body = body;
            this.imageData = imageData;
            this.waitRecentImage = waitRecentImage;
            this.inboxId = inboxId;
            this.urgent = urgent;
        }
    }

    static final class Batch {
        final String account;
        final String talker;
        final List<Item> items;

        Batch(String account, String talker, List<Item> items) {
            this.account = account;
            this.talker = talker;
            this.items = items;
        }

        boolean merged() {
            return items.size() > 1;
        }

        Item last() {
            return items.get(items.size() - 1);
        }

        /** 多句直接换行拼接；群聊里同人合并保留说话人提示，单条原样返回。 */
        String text() {
            if (items.size() == 1) return items.get(0).body;
            StringBuilder sb = new StringBuilder();
            for (Item it : items) {
                String t = it.body == null ? "" : it.body.trim();
                if (t.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
            return sb.toString();
        }

        /** 取最后一张非空图：只认最后发送者的图，避免 A 的图配 B 的话。 */
        String imageData() {
            String lastSender = last().sender;
            for (int i = items.size() - 1; i >= 0; i--) {
                Item it = items.get(i);
                if (lastSender != null && !lastSender.equals(it.sender)) continue;
                String d = it.imageData;
                if (d != null && !d.isEmpty()) return d;
            }
            return null;
        }

        boolean waitRecentImage() {
            for (Item it : items) {
                if (it.waitRecentImage) return true;
            }
            return false;
        }
    }

    private static final class Bucket {
        final List<Item> items = new ArrayList<>();
        long firstAt;
        Flush flush;
        ScheduledFuture<?> timer;
    }

    private final Map<String, Bucket> buckets = new LinkedHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "jj-debounce");
        t.setDaemon(true);
        return t;
    });

    // ------------------------------------------------------------------ 参数

    /** 静默多久就放行。off 返回 0 表示不缓冲。 */
    static int quietMs(SharedPreferences p) {
        String mode = p == null ? "natural" : p.getString("wechat_debounce_mode", "natural");
        switch (mode) {
            case "off": return 0;
            case "fast": return 300; // 快速档：单条只静默 300ms 就放行，兼顾合并与低延迟
            case "steady": return 5000;
            default: return 2500;
        }
    }

    /**
     * 桶里已经有多条时用的窗口，比 quiet 长。
     *
     * 这是 MaiBot 那套「安静 1 秒 / 活跃 3 秒」的语义：对方正在连着说，
     * 就该多等一会儿把话收全，而不是急着抢答第一句。
     */
    static int activeMs(SharedPreferences p) {
        String mode = p == null ? "natural" : p.getString("wechat_debounce_mode", "natural");
        switch (mode) {
            case "off": return 0;
            case "fast": return 1200; // 活跃档：连发时窗口缩短到 1.2s，尽快收全
            case "steady": return 9000;
            default: return 6000;
        }
    }

    /** 整批最多等多久，防止对方一直发、一直不触发。 */
    static int maxWaitMs(SharedPreferences p) {
        String mode = p == null ? "natural" : p.getString("wechat_debounce_mode", "natural");
        switch (mode) {
            case "off": return 0;
            case "fast": return 4000; // 整批最多等 4s，避免对方连发时无限延长
            case "steady": return 12000;
            default: return 10000;
        }
    }

    // ------------------------------------------------------------------ 投递

    void submit(String account, String talker, Item item, SharedPreferences p, Flush flush) {
        int quiet = quietMs(p);
        int active = activeMs(p);
        int maxWait = maxWaitMs(p);
        if (item.urgent) {
            quiet = Math.min(quiet, URGENT_MS);
            active = Math.min(active, URGENT_MS);
        }
        String key = bucketKey(account, talker, item.sender);
        long now = SystemClock.elapsedRealtime();

        if (quiet <= 0) {
            // off：不缓冲，直接放行这一条
            List<Item> one = new ArrayList<>(1);
            one.add(item);
            safeFlush(flush, new Batch(account, talker, one));
            return;
        }

        synchronized (buckets) {
            Bucket b = buckets.get(key);
            if (b == null) {
                b = new Bucket();
                b.firstAt = now;
                buckets.put(key, b);
            }
            b.items.add(item);
            b.flush = flush;
            if (b.timer != null) b.timer.cancel(false);
            long waited = now - b.firstAt;
            // 桶里已经不止一条 = 对方正在连着说，用更长的活跃窗口把话收全
            int window = b.items.size() > 1 ? Math.max(quiet, active) : quiet;
            long delay = Math.max(0, Math.min(window, maxWait - waited));
            b.timer = timer.schedule(() -> flushBucket(key), delay, TimeUnit.MILLISECONDS);
            Log.i(TAG, "debounce_submit n=" + b.items.size() + " window=" + window
                    + " delay=" + delay + " urgent=" + item.urgent + " talker=" + talker);
        }
    }

    /** 群聊按 (account, talker, sender) 分桶，私聊不区分 sender；杜绝 A 的图配 B 的话。 */
    private static String bucketKey(String account, String talker, String sender) {
        String a = account == null ? "" : account;
        String t = talker == null ? "" : talker;
        String s = (t.endsWith("@chatroom") && sender != null) ? sender : "";
        return a + "|" + t + "|" + s;
    }

    /** 立刻放行某个会话（关服务或被要求马上回时用），把积压桶全部冲掉。 */
    void flushAll() {
        List<String> keys;
        synchronized (buckets) {
            keys = new ArrayList<>(buckets.keySet());
        }
        for (String k : keys) flushBucket(k);
    }

    private void flushBucket(String key) {
        Bucket b;
        synchronized (buckets) {
            b = buckets.remove(key);
        }
        if (b == null || b.items.isEmpty() || b.flush == null) return;
        String[] parts = key.split("\\|", 3);
        String account = parts.length > 0 ? parts[0] : "";
        String talker = parts.length > 1 ? parts[1] : "";
        Batch batch = new Batch(account, talker, new ArrayList<>(b.items));
        Log.i(TAG, "debounce_flush n=" + batch.items.size() + " talker=" + talker);
        safeFlush(b.flush, batch);
    }

    private void safeFlush(Flush flush, Batch batch) {
        try {
            flush.onFlush(batch);
        } catch (Throwable t) {
            Log.w(TAG, "debounce_flush_fail " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : (": " + t.getMessage())));
        }
    }

    /** 进程退出时丢掉未触发的桶，避免线程池泄漏。 */
    void shutdown() {
        synchronized (buckets) {
            for (Bucket b : buckets.values()) {
                if (b.timer != null) b.timer.cancel(false);
            }
            buckets.clear();
        }
        timer.shutdownNow();
    }
}
