package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 表情自动收藏与「机器人自己叫什么」的解析。
 *
 * 两者放一起是因为共用同一份会话视角：判定某条表情要不要按账号/会话范围收藏，
 * 以及从配置与帧里凑出机器人自己的昵称集合（群聊里认「我」要用）。
 */
final class InboundSide {
    private static final LinkedHashMap<String, long[]> patStreaks = new LinkedHashMap<>();
    private static final long PAT_STREAK_WINDOW_MS = 90_000L;

    /** 日志标签，与入站管线保持一致。 */
    private static final String TAG = BridgeServer.TAG;

    /**
     * 把聊天里出现的表情收进本地表情库。
     *
     * 调用点已保证：帧合法、白名单命中、未重复。所以这里不存在「扫描未授权会话」。
     * 规则（prefs，默认关闭）：
     *  - wechat_emoji_fav_on      自动收藏总开关，默认 false
     *  - wechat_emoji_fav_scope   只自动收这些会话（空 = 全部白名单会话），完整 account|talker
     *  - wechat_emoji_fav_self    是否收自己发的，默认 true
     *  - wechat_emoji_fav_dedupe  是否跳过库里已有的，默认 true
     * 不发任何表情、不读其他会话。
     */
    static void favoriteEmoji(EmojiFavorites favorites /* 表情收藏组件 */, SharedPreferences prefs /* 当前配置 */,
                              String talker /* 会话 */, String md5 /* 素材标识 */, String b64 /* 图片载荷 */, JSONObject frame /* 来源帧 */) {
        if (favorites == null) return;
        String account = frame.optString("account", "");
        boolean manual = frame.optBoolean("manualFav", false);
        boolean fromSelf = frame.optBoolean("isSend", false);
        if (!manual) {
            boolean auto = prefs.getBoolean("wechat_emoji_fav_on", false);
            boolean observe = prefs.getBoolean("wechat_emoji_observe", false);
            // 自动收藏关、候选观察也关 → 完全不落库（关闭后立即停止，符合验收）
            if (!auto && !observe) return;
            if (!favScopeHit(prefs, account, talker)) {
                Log.i(TAG, "emoji_fav skip scope talker=" + talker);
                return;
            }
            if (fromSelf) {
                if (!prefs.getBoolean("wechat_emoji_fav_self", false)) return;
            } else if (!prefs.getBoolean("wechat_emoji_fav_receive", true)) {
                return;
            }
        }
        boolean dedupe = prefs.getBoolean("wechat_emoji_fav_dedupe", true);
        favorites.save(account, md5, b64, fromSelf ? "self" : "peer", dedupe, manual);
    }

    /** 自动收藏的会话范围；没配就沿用白名单。按完整 account|talker 匹配，避免跨账号放行。 */
    static boolean favScopeHit(SharedPreferences prefs /* 当前配置 */, String account /* 账号 */, String talker /* 会话 */) {
        String raw = prefs.getString("wechat_emoji_fav_scope", "").trim();
        if (raw.isEmpty()) return true;
        String acct = account == null ? "" : account.trim();
        for (String part : raw.split("[\\s,，]+")) {
            String key = part.trim();
            if (key.isEmpty()) continue;
            if (key.equals(talker)) return true;              // 显式裸会话（用户自己写的）
            if (!acct.isEmpty() && key.equals(acct + "|" + talker)) return true;
        }
        return false;
    }

    /** 从帧昵称与配置里凑出机器人自己的昵称集合；frameNick 可为 null。 */
    static Set<String> collectSelfNames(SharedPreferences prefs /* 当前配置 */, String frameNick /* 帧自带昵称 */) {
        Set<String> out = new LinkedHashSet<>();
        if (prefs == null) return out;
        if (frameNick != null) {
            for (String s : frameNick.split("[\r\n]+")) {
                if (!s.trim().isEmpty()) out.add(s.trim());
            }
        }
        String detected = prefs.getString("wechat_detected_nick", "").trim();
        if (!detected.isEmpty()) out.add(detected);
        String custom = prefs.getString("wechat_self_names", "").trim();
        if (!custom.isEmpty()) {
            for (String s : custom.split("[,，;；\r\n]+")) {
                if (!s.trim().isEmpty()) out.add(s.trim());
            }
        }
        return out;
    }

    /** 供 ReplyEngine 渲染环境上下文时判断「哪条是我说的」，不依赖单个帧的昵称。 */
    static Set<String> collectSelfNamesStatic(SharedPreferences prefs /* 当前配置 */) {
        return collectSelfNames(prefs, null);
    }


    static String recordPatStreak(String talker, String sender, long now) {
        String key = (talker == null ? "" : talker) + "|" + (sender == null ? "" : sender);
        int count;
        synchronized (patStreaks) {
            long[] prev = patStreaks.get(key);
            if (prev != null && now - prev[1] <= PAT_STREAK_WINDOW_MS) {
                count = (int) prev[0] + 1;
            } else {
                count = 1;
            }
            patStreaks.put(key, new long[]{count, now});
            if (patStreaks.size() > 64) {
                patStreaks.remove(patStreaks.keySet().iterator().next());
            }
        }
        String where = (talker != null && talker.endsWith("@chatroom")) ? "群聊" : "私聊";
        return "[连拍状态：" + where + "，90秒内对方第 " + count + " 次拍你]";
    }



    /**
         * 把消息交给外部大脑（MaiBot）。
         *
         * @return true 表示已被接管，调用方不要再入本地生成队列
         */
        static boolean forwardToAgent(AgentLink agentLink /* 外部大脑通道 */, String id /* 消息键 */,
                                      String account /* 账号 */, String talker /* 会话 */, String sender /* 发送者 */,
                                      String nick /* 昵称 */, String text /* 正文 */, String imageData /* 图片载荷 */) {
            if (agentLink == null || !agentLink.canForward()) return false;
            boolean hasText = text != null && !text.isEmpty();
            boolean hasImage = imageData != null && !imageData.isEmpty();
            if (!hasText && !hasImage) return false;
            // 能走到这里的群消息一定是点了名（未点名的在上游就被 AmbientContext 收走），
            // 所以这里把「群里」直接当成「这条是冲着麦麦说的」。
            boolean atSelf = talker != null && talker.endsWith("@chatroom");
            if (!agentLink.deliver(id, account, talker, sender, nick, text, imageData, atSelf)) return false;
            InboundLog.logIn(text, text, "maibot");
            return true;
        }
}
