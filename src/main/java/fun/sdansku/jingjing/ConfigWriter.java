package fun.sdansku.jingjing;

import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 微信配置的字段写入：把界面提交的 JSON 落到 SharedPreferences。
 *
 * 从 {@link WebBridge} 拆出来是因为这块是 90 多行同构的「键名 → 类型 → 夹取范围」映射，
 * 与桥接、线程、推送都无关；单独成类后改配置项只动这一个文件，也让桥回到可读体量。
 *
 * 每个字段都先判存在再写，缺省值取界面默认；数值一律夹到合法区间——界面参数属于外部输入。
 */
final class ConfigWriter {
    /** 工具类不创建实例。 */
    private ConfigWriter() {}

    /** 把配置对象里出现的键写入编辑器；未出现的键保持原值。 */
    static void apply(SharedPreferences.Editor ed /* 目标编辑器 */, JSONObject o /* 界面提交的配置 */) {
if (o.has("enabled")) ed.putBoolean("wechat_enabled", o.optBoolean("enabled", false));
if (o.has("fastMode")) ed.putBoolean("wechat_fast_mode", o.optBoolean("fastMode", true));
if (o.has("autoSend")) ed.putBoolean("wechat_auto_send", o.optBoolean("autoSend", false));
if (o.has("image")) ed.putBoolean("wechat_image", o.optBoolean("image", true));
if (o.has("voice")) ed.putBoolean("wechat_voice", o.optBoolean("voice", true));
if (o.has("ttsReply")) ed.putBoolean("wechat_tts_reply", o.optBoolean("ttsReply", true));
if (o.has("emoji")) ed.putBoolean("wechat_emoji", o.optBoolean("emoji", true));
if (o.has("pat")) ed.putBoolean("wechat_pat", o.optBoolean("pat", true));
if (o.has("patBack")) ed.putBoolean("wechat_pat_back", o.optBoolean("patBack", true));
if (o.has("keepAlive")) ed.putBoolean("wechat_keep_alive", o.optBoolean("keepAlive", true));
if (o.has("quoteReply")) ed.putBoolean("wechat_quote_reply", o.optBoolean("quoteReply", true));
if (o.has("patBackChance")) ed.putInt("wechat_pat_back_chance",
                    Math.max(0, Math.min(100, o.optInt("patBackChance", 100))));
if (o.has("replyChance")) ed.putInt("wechat_reply_chance",
                    Math.max(0, Math.min(100, o.optInt("replyChance", 75))));
if (o.has("replyDelayMin")) ed.putInt("wechat_reply_delay_min",
                    Math.max(0, Math.min(120, o.optInt("replyDelayMin", 0))));
if (o.has("replyDelayMax")) ed.putInt("wechat_reply_delay_max",
                    Math.max(0, Math.min(120, o.optInt("replyDelayMax", 1))));
if (o.has("splitReply")) ed.putBoolean("wechat_split_reply",
                    o.optBoolean("splitReply", true));
if (o.has("splitMax")) ed.putInt("wechat_split_max",
                    Math.max(1, Math.min(3, o.optInt("splitMax", 3))));
if (o.has("debounceMode")) {
                String dm = o.optString("debounceMode", "natural");
                if ("off".equals(dm) || "fast".equals(dm) || "natural".equals(dm) || "steady".equals(dm)) {
                    ed.putString("wechat_debounce_mode", dm);
                }
}
if (o.has("weatherProvider")) {
                String wp = o.optString("weatherProvider", "wttr");
                if ("wttr".equals(wp) || "open-meteo".equals(wp)) ed.putString("wechat_weather_provider", wp);
}
if (o.has("weatherKey")) {
                String wk = o.optString("weatherKey", "").trim();
                ed.putString("wechat_weather_key", wk.length() > 128 ? wk.substring(0, 128) : wk);
}
if (o.has("logLevel")) {
                int lv = Math.max(0, Math.min(4, o.optInt("logLevel", 2)));
                ed.putInt("wechat_log_level", lv);
                ChatLog.logcatLevel = lv;
}
if (o.has("syncHeartbeatSec")) {
                ed.putInt("wechat_sync_heartbeat_sec",
                        Math.max(BridgeServer.DEFAULT_SYNC_HEARTBEAT_SEC,
                                Math.min(120, o.optInt("syncHeartbeatSec",
                                        BridgeServer.DEFAULT_SYNC_HEARTBEAT_SEC))));
}
if (o.has("webOn")) {
                boolean on = o.optBoolean("webOn", true);
                ed.putBoolean("wechat_web_on", on);
                // 关掉就顺手重新推 cfg，免得 hook 侧还留着旧的联网能力
                if (!on) ed.putInt("wechat_web_daily", 0);
}
if (o.has("webDaily")) ed.putInt("wechat_web_daily",
                    Math.max(0, Math.min(5000, o.optInt("webDaily", 200))));
if (o.has("ambientOn")) ed.putBoolean("wechat_ambient_on", o.optBoolean("ambientOn", true));
if (o.has("ambientLines")) ed.putInt("wechat_ambient_lines",
                    Math.max(0, Math.min(20, o.optInt("ambientLines", 8))));
if (o.has("groupQuoteTrigger")) ed.putBoolean("wechat_group_quote_trigger",
                    o.optBoolean("groupQuoteTrigger", false));
if (o.has("quietOn")) ed.putBoolean("wechat_quiet_on", o.optBoolean("quietOn", true));
if (o.has("quietStart")) ed.putInt("wechat_quiet_start",
                    Math.max(0, Math.min(23, o.optInt("quietStart", 1))));
if (o.has("quietEnd")) ed.putInt("wechat_quiet_end",
                    Math.max(0, Math.min(23, o.optInt("quietEnd", 8))));
if (o.has("allow")) ed.putString("wechat_allow", o.optString("allow", ""));
if (o.has("trigger")) ed.putString("wechat_trigger", o.optString("trigger", "/鲸鲸"));
if (o.has("selfNames")) ed.putString("wechat_self_names", o.optString("selfNames", ""));
if (o.has("admin")) ed.putString("wechat_admin", o.optString("admin", ""));
if (o.has("blockWords")) ed.putString("wechat_block_words", o.optString("blockWords", ""));
if (o.has("cooldown")) {
                int cd = Math.max(0, Math.min(3600, o.optInt("cooldown", CommandRouter.DEFAULT_COOLDOWN_SEC)));
                ed.putInt("wechat_cooldown_sec", cd);
}
if (o.has("quota")) {
                int qt = Math.max(0, Math.min(1000, o.optInt("quota", CommandRouter.DEFAULT_DAILY_QUOTA)));
                ed.putInt("wechat_daily_quota", qt);
}
if (o.has("emojiSendChance")) ed.putInt("wechat_emoji_send_chance",
                    Math.max(0, Math.min(100, o.optInt("emojiSendChance", 40))));
if (o.has("emojiSendFallback")) ed.putBoolean("wechat_emoji_send_fallback",
                    o.optBoolean("emojiSendFallback", true));
if (o.has("emojiSendDebug")) ed.putBoolean("wechat_emoji_send_debug",
                    o.optBoolean("emojiSendDebug", false));
if (o.has("proactiveOn")) ed.putBoolean("wechat_proactive_on",
                    o.optBoolean("proactiveOn", false));
if (o.has("proactiveAfterMin")) ed.putInt("wechat_proactive_after_min",
                    Math.max(10, Math.min(1440, o.optInt("proactiveAfterMin", 90))));
if (o.has("proactiveDaily")) ed.putInt("wechat_proactive_daily",
                    Math.max(0, Math.min(10, o.optInt("proactiveDaily", 2))));
if (o.has("proactiveChance")) ed.putInt("wechat_proactive_chance",
                    Math.max(0, Math.min(100, o.optInt("proactiveChance", 30))));
if (o.has("embeddingModel")) ed.putString("embedding_model",
                    o.optString("embeddingModel", "").trim());
if (o.has("embeddingEndpoint")) ed.putString("embedding_endpoint",
                    o.optString("embeddingEndpoint", "").trim());
if (o.has("remoteToolsOn")) ed.putBoolean("wechat_remote_tools_on",
                    o.optBoolean("remoteToolsOn", false));
if (o.has("remoteToolsUrl")) ed.putString("wechat_remote_tools_url",
                    o.optString("remoteToolsUrl", "").trim());
if (o.has("remoteToolsToken")) ed.putString("wechat_remote_tools_token",
                    o.optString("remoteToolsToken", "").trim());
    }
}
