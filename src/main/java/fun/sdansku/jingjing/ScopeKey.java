package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.util.Log;

/**
 * 会话键的唯一入口。
 *
 * 之前 {@code "wechat:" + account + ":" + talker} 在四处各拼各的，问题不在拼错，
 * 而在**没有校验**：account 取不到时写成 {@code self}，取到时写成真实账号，同一个私聊
 * 于是分裂成两条记忆链（实测 291 条 vs 11 条）；hook 上报的 {@code 账号|会话} 复合值
 * 被当成 talker 传下来时，又会写出第三段带竖线的畸形链（实测 7 条）。
 *
 * 这里的约定：
 *   - 结构固定三段 {@code wechat:<account|self>:<talker>}
 *   - 生成一律走 {@link #of}，不要在外面手拼
 *   - 收进来的旧键走 {@link #normalize}，能修的修（竖线复合值拆回账号+会话），修不了返回 null
 *   - {@link #check} 供写入路径做归属断言：scope 的会话段必须就是本次的 talker
 *
 * 逻辑对照 AstrBot 的 {@code create_event_writer(conversation_id, unified_msg_origin=...)}：
 * 写路径校验身份归属，读路径才敢信。
 */
final class ScopeKey {

    private static final String TAG = BridgeServer.TAG;
    static final String PREFIX = "wechat:";
    /** account 缺席时的占位，与历史数据保持一致，不要改成空串。 */
    static final String SELF = "self";
    /** 会话段异常时的兜底，单独成链，宁可少召回也不静默串。 */
    static final String UNKNOWN = "unknown";

    /** 由 WechatService 在 onCreate 时挂上，用于 account 缺席时回退到已登录账号。 */
    private static volatile SharedPreferences prefsRef;

    private ScopeKey() {}

    static void attach(SharedPreferences prefs) {
        prefsRef = prefs;
    }

    /**
     * account 缺席时的回退账号。
     *
     * 之前 account 取不到就永久写成 {@code self}，等之后取到了又用真实账号，
     * 同一会话于是裂成两条链。只要这台机器曾经握手成功过，这里就能兜住。
     */
    private static String fallbackAccount() {
        SharedPreferences p = prefsRef;
        if (p == null) return "";
        String a = p.getString("wechat_account", "");
        return a == null ? "" : cleanId(a);
    }

    /** 对外暴露的回退账号：面板试聊绑定真实会话时用它补账号段。 */
    static String accountForScope() {
        String a = fallbackAccount();
        return a.isEmpty() ? SELF : a;
    }

    /** 唯一生成入口：account 为空归到 self，talker 做结构清洗。 */
    static String of(String account, String talker) {
        String a = cleanId(account);
        if (a.isEmpty()) a = fallbackAccount();
        if (a.isEmpty()) a = SELF;
        String t = cleanTalker(talker);
        return PREFIX + a + ":" + t;
    }

    /**
     * 归一化一个已有的 scope 字符串。
     *
     * - 非 wechat 键（例如 UI 预览用的 {@code ui:bot-live-xxx}）原样返回，不碰别人的键空间
     * - {@code 账号|会话} 这种 hook 复合值拆开：前半当账号、后半当会话
     * - 缺账号补 {@code self}，会话段为空或全是非法字符则返回 null（调用方跳过，不落库）
     */
    static String normalize(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (!s.startsWith(PREFIX)) return s;
        String rest = s.substring(PREFIX.length());
        int i = rest.indexOf(':');
        if (i < 0) return null;
        String account = cleanId(rest.substring(0, i));
        String tail = rest.substring(i + 1);
        if (tail.indexOf('|') >= 0) {
            // hook 的 账号|会话 复合格式：前段其实是账号，不是会话的一部分
            int bar = tail.indexOf('|');
            String left = cleanId(tail.substring(0, bar));
            String right = cleanTalker(tail.substring(bar + 1));
            if (!left.isEmpty()) account = left;
            tail = right;
        } else {
            tail = cleanTalker(tail);
        }
        if (tail.isEmpty()) return null;
        if (account.isEmpty()) {
            account = fallbackAccount();
            if (account.isEmpty()) account = SELF;
        }
        String out = PREFIX + account + ":" + tail;
        // 只在校正过的时候留痕，正常写入不产生噪音；排查串味/分裂时看这一行就够
        if (!out.equals(s)) Log.i(TAG, "scope_fixed " + s + " -> " + out);
        return out;
    }

    /** 取 scope 里的会话段；非 wechat 键或结构不对返回 null。 */
    static String talkerOf(String scope) {
        if (scope == null) return null;
        String s = scope.trim();
        if (!s.startsWith(PREFIX)) return null;
        int i = s.indexOf(':', PREFIX.length());
        return i < 0 ? null : s.substring(i + 1);
    }

    /**
     * 归属断言：scope 的会话段必须就是本次的 talker。
     *
     * 不一致说明上游把 A 的会话键用在了 B 的回复上 —— 这正是最该被拦下的串味。
     * 生产不抛异常，改成按 talker 重建并记一条告警，调用方立刻拿到正确键。
     */
    static String check(String scope, String talker) {
        String got = normalize(scope);
        String account = accountOf(got);
        String fixed = of(account, talker);
        if (got == null || !got.equals(fixed)) {
            Log.w(TAG, "scope_mismatch got=" + safe(got) + " want=" + safe(fixed)
                    + " talker=" + safe(talker) + " -> 按 talker 重建");
            return fixed;
        }
        return got;
    }

    /** 从 scope 里取账号段；没有就返回空串。 */
    static String accountOf(String scope) {
        if (scope == null) return "";
        String s = scope.trim();
        if (!s.startsWith(PREFIX)) return "";
        int i = s.indexOf(':', PREFIX.length());
        return i < 0 ? "" : s.substring(PREFIX.length(), i);
    }

    // ---------------- 清洗 ----------------

    /** 账号/会话 ID 里不该出现的：竖线（复合分隔符）、冒号（破坏三段结构）、空白。 */
    private static String cleanId(String v) {
        if (v == null) return "";
        String s = v.trim();
        int bar = s.indexOf('|');
        if (bar >= 0) s = s.substring(0, bar).trim();
        if (s.indexOf(':') >= 0) s = s.replace(':', '_');
        s = s.replaceAll("\\s+", "");
        return s;
    }

    private static String cleanTalker(String v) {
        String s = cleanId(v);
        if (!s.isEmpty()) return s;
        if (v != null && v.trim().indexOf('|') >= 0) {
            // 竖线左边如果就是账号，右边才是会话
            String tail = v.trim();
            int bar = tail.indexOf('|');
            String right = cleanId(tail.substring(bar + 1));
            if (!right.isEmpty()) return right;
        }
        return UNKNOWN;
    }

    private static String safe(String v) {
        return v == null ? "null" : v;
    }
}