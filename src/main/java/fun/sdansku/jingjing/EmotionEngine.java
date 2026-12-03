package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 九维情绪向量：按会话(talker)各自维护一份，随时间指数衰减回基线，关键词驱动。
 *
 * <p>设计取向是「克制」：情绪只影响语气倾向，不产出具体行为指令。
 * 向量每一维都在 [0,1]，BASE 是这个人格平时的默认状态，越偏离基线越「显著」，
 * 只有显著度 &gt; 0.12 的维度才会被 {@link #render} 说出来。</p>
 *
 * <p>全部状态是进程内静态的（Hook 进程单实例），并顺带把整份状态以 JSON
 * 存进 SharedPreferences 的 {@code emotion_state}，进程重启后由 {@link #load} 读回。
 * 任何 IO / 解析异常都静默忽略，绝不影响主回复流程。</p>
 */
final class EmotionEngine {
    private static final String TAG = BridgeServer.TAG;

    /** prefs 里的状态键：{"talker":{"v":[9 个 double],"ts":毫秒}} */
    private static final String PREF_STATE = "emotion_state";
    /** 设置里的总开关，默认开。 */
    private static final String PREF_SWITCH = "wechat_emotion_on";

    /** 维度数量。 */
    private static final int DIM = 9;

    // 维度索引（对外可见，给 TTS 路由 / 调试用）
    static final int JOY = 0;          // 开心
    static final int TRUST = 1;        // 信任
    static final int FEAR = 2;         // 恐惧
    static final int SURPRISE = 3;     // 惊讶
    static final int SADNESS = 4;      // 难过
    static final int DISGUST = 5;      // 反感
    static final int ANGER = 6;        // 生气
    static final int ANTICIPATION = 7; // 期待
    static final int LOVE = 8;         // 亲密

    private static final String[] NAMES = {
            "开心", "信任", "恐惧", "惊讶", "难过", "反感", "生气", "期待", "亲密"
    };

    /** 基线：默认有点信任、有点亲密，其余很低。 */
    static final double[] BASE = {0.05, 0.30, 0.05, 0.05, 0.05, 0.05, 0.05, 0.05, 0.20};

    /** 半衰期 30 分钟。 */
    private static final double HALF_LIFE_MS = 1_800_000.0;
    /** 每次 observe 把没命中的维往基线拉的比例。 */
    private static final double PULL_BACK = 0.98;
    /** 输出阈值：显著度（v - BASE）超过它才算「这一刻真有这个情绪」。 */
    private static final double SALIENT_MIN = 0.12;

    /** 关键词表，按维度索引；中文口语向，可继续扩充。 */
    private static final String[][] KEYS = {
            // JOY
            {"哈哈", "开心", "高兴", "太好了", "好棒", "棒", "赞", "喜欢", "谢谢", "可爱", "萌", "666"},
            // TRUST
            {"可靠", "相信", "放心", "拜托", "靠你", "信任", "交给你"},
            // FEAR
            {"害怕", "怕", "吓", "担心", "危险", "恐怖"},
            // SURPRISE
            {"真的吗", "居然", "没想到", "哇", "震惊", "天啊", "离谱"},
            // SADNESS
            {"难过", "伤心", "哭", "委屈", "失落", "唉", "好累", "心累", "孤独"},
            // DISGUST
            {"恶心", "吐了", "反感", "恶臭", "嫌弃"},
            // ANGER
            {"滚", "傻逼", "烦", "闭嘴", "讨厌", "废物", "气死", "去死", "沙雕"},
            // ANTICIPATION
            {"期待", "等下", "马上", "准备", "要来", "快到了"},
            // LOVE
            {"喜欢你", "爱你", "想你", "抱抱", "亲亲", "宝贝", "老婆", "娶你", "心动"}
    };

    private static final Object LOCK = new Object();
    /** talker -> 9 维向量 */
    static final Map<String, double[]> STATE = new HashMap<>();
    /** talker -> 该状态最后一次衰减的时间（毫秒） */
    static final Map<String, Long> TS = new HashMap<>();

    /** 是否已经从 prefs 读回过分（首次传入 prefs 时惰性 load）。 */
    private static volatile boolean loaded = false;

    private EmotionEngine() {
    }

    /** 开关：默认开，可在设置 prefs 里关掉。 */
    /** 情绪 → TTS 音色映射（OpenAI 兼容 voice 名）；未知/平静返回 null 用默认。 */
    static String voiceFor(String dominant) {
        if (dominant == null) return null;
        switch (dominant) {
            case "开心": return "nova";
            case "信任": return "alloy";
            case "恐惧": return "shimmer";
            case "惊讶": return "fable";
            case "难过": return "shimmer";
            case "反感": return "onyx";
            case "生气": return "onyx";
            case "期待": return "nova";
            case "亲密": return "nova";
            default: return null;
        }
    }

    static boolean enabled(SharedPreferences p) {
        return p != null && p.getBoolean(PREF_SWITCH, true);
    }

    /** 从 prefs 读回 emotion_state（只成功读一次）。 */
    static void load(SharedPreferences p) {
        if (p == null) return;
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            String raw = null;
            try {
                raw = p.getString(PREF_STATE, "");
            } catch (Throwable ignored) {
            }
            if (raw == null || raw.isEmpty()) return;
            try {
                JSONObject root = new JSONObject(raw);
                Iterator<String> it = root.keys();
                while (it != null && it.hasNext()) {
                    String talker = it.next();
                    if (talker == null || talker.isEmpty()) continue;
                    JSONObject one = root.optJSONObject(talker);
                    if (one == null) continue;
                    JSONArray arr = one.optJSONArray("v");
                    if (arr == null || arr.length() < DIM) continue;
                    double[] v = new double[DIM];
                    for (int i = 0; i < DIM; i++) {
                        double d = arr.optDouble(i, BASE[i]);
                        if (Double.isNaN(d) || Double.isInfinite(d)) d = BASE[i];
                        v[i] = clamp01(d);
                    }
                    STATE.put(talker, v);
                    TS.put(talker, one.optLong("ts", System.currentTimeMillis()));
                }
                Log.i(TAG, "emotion_load n=" + STATE.size());
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 入站消息喂给情绪：先按时间衰减，再按关键词加权重，
     * 没命中的维轻微往基线回落（避免越聊越极端）。
     */
    static void observe(SharedPreferences p, String talker, String text) {
        if (!enabled(p)) return;
        if (talker == null || talker.trim().isEmpty()) return;
        if (text == null || text.isEmpty()) return;
        if (text.length() > 4000) text = text.substring(0, 4000);
        if (!loaded) load(p);

        long now = System.currentTimeMillis();
        boolean hitAny = false;
        String top = null;
        synchronized (LOCK) {
            decay(talker, now);
            double[] v = STATE.get(talker);
            if (v == null) {
                v = BASE.clone();
                STATE.put(talker, v);
                TS.put(talker, now);
            }
            boolean[] hit = new boolean[DIM];
            for (int i = 0; i < DIM; i++) {
                String[] keys = KEYS[i];
                if (keys == null) continue;
                for (int j = 0; j < keys.length; j++) {
                    String kw = keys[j];
                    if (kw == null || kw.isEmpty() || !text.contains(kw)) continue;
                    hit[i] = true;
                    hitAny = true;
                    // 关键词越长，情绪越明确：0.08 ~ 0.15
                    double delta = 0.08 + 0.02 * Math.min(3, kw.length() - 1);
                    if (delta > 0.15) delta = 0.15;
                    v[i] = clamp01(Math.min(1.0, v[i] + delta));
                    if (top == null) top = NAMES[i];
                }
            }
            if (!hitAny) return;
            for (int i = 0; i < DIM; i++) {
                if (hit[i]) continue;
                v[i] = BASE[i] + (v[i] - BASE[i]) * PULL_BACK;
            }
            TS.put(talker, now);
            persistLocked(p);
        }
        if (hitAny) {
            Log.i(TAG, "emotion_hit talker=" + ChatLog.shortName(talker)
                    + " key=" + top + " dominant=" + dominant(talker));
        }
    }

    /**
     * 给 ambient 用的一句话：只在该会话确有显著情绪时返回，否则 ""。
     * 刻意写得含糊、不指挥具体行为。
     */
    static String render(SharedPreferences p, String talker) {
        if (!enabled(p)) return "";
        if (talker == null || talker.isEmpty()) return "";
        if (!loaded) load(p);
        synchronized (LOCK) {
            double[] v = STATE.get(talker);
            if (v == null) return "";
            decay(talker, System.currentTimeMillis());
            v = STATE.get(talker);
            if (v == null) return "";
            int first = -1;
            int second = -1;
            double best = 0.0;
            double secondBest = 0.0;
            for (int i = 0; i < DIM; i++) {
                double s = v[i] - BASE[i];
                if (s > best) {
                    second = first;
                    secondBest = best;
                    first = i;
                    best = s;
                } else if (s > secondBest) {
                    second = i;
                    secondBest = s;
                }
            }
            if (first < 0 || best <= SALIENT_MIN) return "";
            StringBuilder sb = new StringBuilder(64);
            sb.append("【你此刻的心情】主要是 ").append(NAMES[first]);
            if (second >= 0 && secondBest > SALIENT_MIN) {
                sb.append("、").append(NAMES[second]);
            }
            sb.append("，语气可以自然带一点，但别刻意点破。");
            return sb.toString();
        }
    }

    /** 主导情绪中文名，给 TTS 路由用；没有显著情绪时返回 "平静"。 */
    static String dominant(String talker) {
        if (talker == null || talker.isEmpty() || !loaded) return "平静";
        synchronized (LOCK) {
            if (!STATE.containsKey(talker)) return "平静";
            decay(talker, System.currentTimeMillis());
            double[] v = STATE.get(talker);
            if (v == null) return "平静";
            int best = -1;
            double bestS = 0.0;
            for (int i = 0; i < DIM; i++) {
                double s = v[i] - BASE[i];
                if (s > bestS) {
                    bestS = s;
                    best = i;
                }
            }
            if (best < 0 || bestS <= SALIENT_MIN) return "平静";
            return NAMES[best];
        }
    }

    /** 按半衰期把每维从上次时间向 BASE 指数逼近（调用方通常已持锁，这里可重入）。 */
    private static void decay(String talker, long now) {
        if (talker == null || talker.isEmpty()) return;
        synchronized (LOCK) {
            double[] v = STATE.get(talker);
            if (v == null) return;
            Long last = TS.get(talker);
            long ts = last == null ? now : last;
            long dt = now - ts;
            if (dt <= 0L) {
                TS.put(talker, now);
                return;
            }
            double factor = Math.pow(0.5, dt / HALF_LIFE_MS);
            for (int i = 0; i < DIM; i++) {
                v[i] = BASE[i] + (v[i] - BASE[i]) * factor;
            }
            TS.put(talker, now);
        }
    }

    /** 把整份 STATE/TS 写成 JSON 存进 prefs；异常/存不下都忽略。 */
    private static void persistLocked(SharedPreferences p) {
        if (p == null) return;
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, double[]> e : STATE.entrySet()) {
                String talker = e.getKey();
                double[] v = e.getValue();
                if (talker == null || talker.isEmpty() || v == null) continue;
                JSONObject one = new JSONObject();
                JSONArray arr = new JSONArray();
                for (int i = 0; i < DIM; i++) arr.put(round3(v[i]));
                one.put("v", arr);
                Long ts = TS.get(talker);
                one.put("ts", ts == null ? System.currentTimeMillis() : ts.longValue());
                root.put(talker, one);
            }
            p.edit().putString(PREF_STATE, root.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static double round3(double d) {
        return Math.round(d * 1000.0) / 1000.0;
    }

    private static double clamp01(double d) {
        if (d < 0.0) return 0.0;
        if (d > 1.0) return 1.0;
        return d;
    }
}
