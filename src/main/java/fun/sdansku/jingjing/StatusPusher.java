package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.Locale;

/**
 * 向 WebView 推送运行状态：主页卡片、控制面板、版本号。
 *
 * 从 {@link MainActivity} 拆出来是因为它只做「把当前配置与运行信息拼成 JSON 交给界面」，
 * 既决定不了业务也改不了状态；活动本身只负责在合适的时机调用一次推送。
 */
final class StatusPusher {
    /** 宿主活动：WebView 与后台线程在那边。 */
    private final MainActivity activity;

    /** 绑定宿主活动。 */
    StatusPusher(MainActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    /** 工具清单单独兜底：这里出任何问题都不能拖垮整个控制中心数据。 */
    org.json.JSONArray toolsJson(android.content.SharedPreferences p) {
        try {
            return ToolRegistry.catalogJson(p);
        } catch (Throwable t) {
            android.util.Log.w("JingjingUI", "toolsJson fail " + t.getClass().getSimpleName() + " " + t.getMessage());
            return new org.json.JSONArray();
        }
    }

    void publishControlData() {
        if (activity.destroyed || activity.vault == null || !activity.pageReady) return;
        activity.uiOps.execute(() -> {
            if (activity.destroyed) return;
            SharedPreferences p = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
            try {
                JSONArray inboxAll = InboxStore.snapshot();
                JSONArray inboxDelta = new JSONArray();
                boolean inboxReset = activity.lastPushedInboxId == 0L;
                long maxInboxId = activity.lastPushedInboxId;
                for (int i = 0; i < inboxAll.length(); i++) {
                    JSONObject it = inboxAll.optJSONObject(i);
                    if (it == null) continue;
                    long iid = it.optLong("id", 0L);
                    // 用 >= 或仍在 queued/刚完成（取前 15 条保证状态更新不卡在「处理中」）
                    if (inboxReset || i < 15 || iid >= activity.lastPushedInboxId) {
                        inboxDelta.put(it);
                        if (iid > maxInboxId) maxInboxId = iid;
                    }
                }
                if (maxInboxId > activity.lastPushedInboxId) activity.lastPushedInboxId = maxInboxId;
                JSONObject wechat = new JSONObject()
                        .put("enabled", p.getBoolean("wechat_enabled", false))
                        .put("fastMode", p.getBoolean("wechat_fast_mode", true))
                        .put("autoSend", p.getBoolean("wechat_auto_send", false))
                        .put("image", p.getBoolean("wechat_image", true))
                        .put("voice", p.getBoolean("wechat_voice", true))
                        .put("ttsReply", p.getBoolean("wechat_tts_reply", true))
                        .put("emoji", p.getBoolean("wechat_emoji", true))
                        .put("pat", p.getBoolean("wechat_pat", true))
                        .put("patBack", p.getBoolean("wechat_pat_back", true))
                        .put("keepAlive", p.getBoolean("wechat_keep_alive", true))
                        .put("quoteReply", p.getBoolean("wechat_quote_reply", true))
                        .put("patBackChance", p.getInt("wechat_pat_back_chance", 100))
                        .put("replyChance", p.getInt("wechat_reply_chance", 75))
                        .put("replyDelayMin", p.getInt("wechat_reply_delay_min", 0))
                        .put("replyDelayMax", p.getInt("wechat_reply_delay_max", 1))
                        .put("splitReply", p.getBoolean("wechat_split_reply", true))
                        .put("splitMax", p.getInt("wechat_split_max", 3))
                        .put("debounceMode", p.getString("wechat_debounce_mode", "natural"))
                        .put("logLevel", p.getInt("wechat_log_level", 2))
                        .put("quietOn", p.getBoolean("wechat_quiet_on", true))
                        .put("quietStart", p.getInt("wechat_quiet_start", 1))
                        .put("quietEnd", p.getInt("wechat_quiet_end", 8))
                        .put("webOn", p.getBoolean("wechat_web_on", true))
                        .put("webDaily", p.getInt("wechat_web_daily", 200))
                        .put("weatherProvider", p.getString("wechat_weather_provider", "open-meteo"))
                        .put("weatherKeySet", !p.getString("wechat_weather_key", "").trim().isEmpty())
                        .put("ambientOn", p.getBoolean("wechat_ambient_on", true))
                        .put("ambientLines", p.getInt("wechat_ambient_lines", 8))
                        .put("groupQuoteTrigger", p.getBoolean("wechat_group_quote_trigger", false))
                        .put("emojiSendChance", p.getInt("wechat_emoji_send_chance", 40))
                        .put("emojiSendFallback", p.getBoolean("wechat_emoji_send_fallback", true))
                        .put("emojiSendDebug", p.getBoolean("wechat_emoji_send_debug", false))
                        .put("proactiveOn", p.getBoolean("wechat_proactive_on", false))
                        .put("proactiveAfterMin", p.getInt("wechat_proactive_after_min", 90))
                        .put("proactiveDaily", p.getInt("wechat_proactive_daily", 2))
                        .put("proactiveChance", p.getInt("wechat_proactive_chance", 30))
                        .put("embeddingModel", p.getString("embedding_model", ""))
                        .put("embeddingEndpoint", p.getString("embedding_endpoint", ""))
                        .put("remoteToolsOn", p.getBoolean("wechat_remote_tools_on", false))
                        .put("remoteToolsUrl", p.getString("wechat_remote_tools_url", ""))
                        .put("remoteToolsToken", p.getString("wechat_remote_tools_token", ""))
                        .put("remoteToolsStatus", RemoteTools.statusText())
                        .put("allow", p.getString("wechat_allow", ""))
                        .put("trigger", p.getString("wechat_trigger", CommandRouter.DEFAULT_TRIGGER))
                        .put("selfNames", p.getString("wechat_self_names", ""))
                        .put("admin", p.getString("wechat_admin", ""))
                        .put("cooldown", p.getInt("wechat_cooldown_sec", CommandRouter.DEFAULT_COOLDOWN_SEC))
                        .put("quota", p.getInt("wechat_daily_quota", CommandRouter.DEFAULT_DAILY_QUOTA))
                        .put("blockWords", p.getString("wechat_block_words", ""))
                        .put("connected", p.getBoolean("wechat_connected", false))
                        .put("wxver", p.getString("wechat_wxver", ""))
                        .put("detectedNick", p.getString("wechat_detected_nick", ""))
                        .put("state", p.getString("wechat_state", "尚未收到微信连接"))
                        .put("lastChat", p.getString("wechat_last_chat", ""))
                        .put("preview", p.getString("wechat_preview", ""))
                        .put("previewSession", p.getString("wechat_preview_session", ""))
                        .put("inboxDelta", inboxDelta)
                        .put("inboxReset", inboxReset)
                        .put("logStats", InboxStore.statsJson())
                        .put("syncHeartbeatSec", p.getInt("wechat_sync_heartbeat_sec",
                                BridgeServer.DEFAULT_SYNC_HEARTBEAT_SEC))
                        .put("chatRules", p.getString(ChatRuleStore.PREF_KEY, "{}"));

                ContactStore.Snapshot cs = ContactStore.load(activity);
                JSONArray cItems = new JSONArray();
                for (ContactStore.Entry e : cs.items) {
                    cItems.put(new JSONObject().put("u", e.username).put("n", e.name).put("g", e.group).put("r", e.recent));
                }
                JSONObject contacts = new JSONObject()
                        .put("account", cs.account)
                        .put("updatedAt", cs.updatedAt)
                        .put("items", cItems);

                JSONArray kbArr = new JSONArray();
                int memoN = 0;
                MemoryStore ms = new MemoryStore(activity);
                try {
                    for (KnowledgeStore.Entry k : new KnowledgeStore(ms).list(100, "")) {
                        kbArr.put(new JSONObject().put("id", k.id).put("q", k.question).put("a", k.answer));
                    }
                    android.database.Cursor mc = ms.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM memos", null);
                    try { if (mc.moveToFirst()) memoN = mc.getInt(0); } finally { mc.close(); }
                } catch (RuntimeException ignored) {
                } finally { ms.close(); }

                String bkEp = p.getString("backup_endpoint", "").trim();
                String bkMd = p.getString("backup_model", "").trim();
                JSONObject modelInfo = new JSONObject()
                        .put("ready", activity.vault.ready())
                        .put("model", p.getString("model", ""))
                        .put("endpoint", p.getString("endpoint", ""))
                        .put("hasBackup", !bkEp.isEmpty() && !bkMd.isEmpty())
                        .put("backupModel", bkMd)
                        .put("hasToken", new File(activity.getFilesDir(), BridgeServer.TOKEN_FILE).isFile())
                        .put("hasStt", !p.getString("stt_endpoint", "").trim().isEmpty() && !p.getString("stt_model", "").trim().isEmpty())
                        .put("hasTts", !p.getString("tts_endpoint", "").trim().isEmpty() && !p.getString("tts_model", "").trim().isEmpty())
                        .put("appVersion", appVersion());

                JSONArray emojiArr = new JSONArray();
                try {
                    File ef = new File(activity.getFilesDir(), "emoji_cache.json");
                    if (ef.isFile() && ef.length() > 0 && ef.length() < 512 * 1024) {
                        byte[] eb = new byte[(int) ef.length()];
                        FileInputStream ein = new FileInputStream(ef);
                        try { int eo = 0; while (eo < eb.length) { int en = ein.read(eb, eo, eb.length - eo); if (en < 0) break; eo += en; } }
                        finally { try { ein.close(); } catch (Exception ignored) {} }
                        org.json.JSONArray ei = new JSONObject(new String(eb, "UTF-8")).optJSONArray("items");
                        if (ei != null) emojiArr = ei;
                    }
                } catch (Exception ignored) {}
                JSONArray skillsArr = new JSONArray();
                for (SkillStore.Skill sk : SkillStore.list(activity)) {
                    skillsArr.put(sk.toJson());
                }
                JSONArray mediaArr = new JSONArray();
                for (MediaLibrary.Item mi : MediaLibrary.list(activity)) {
                    mediaArr.put(new JSONObject().put("id", mi.id).put("tag", mi.tag).put("bytes", mi.bytes));
                }
                JSONObject root = new JSONObject()
                        .put("wechat", wechat)
                        .put("contacts", contacts)
                        .put("kb", kbArr)
                        .put("media", mediaArr)
                        .put("emoji", emojiArr)
                        .put("skills", skillsArr)
                        // 技能开关和 Linux 根目录放在顶层，与 skills 并列：UI 的 ControlData 就是从顶层读的。
                        // 以前只塞在 wechat 子对象里，界面永远读到 undefined → 开关显示成「关」。
                        .put("skillShellOn", SkillStore.shellAllowed(activity))
                        .put("skillRootfs", SkillRunner.rootfs(activity))
                        .put("tools", toolsJson(p))
                        .put("memoCount", memoN)
                        .put("model", modelInfo);
                org.json.JSONArray __tools = root.optJSONArray("tools");
                android.util.Log.i("JingjingUI", "control_tools count=" + (__tools == null ? -1 : __tools.length()));
                activity.emit("__nativeControl", root);
            } catch (Throwable t) {
                android.util.Log.w("JingjingUI", "control_data fail " + t.getClass().getSimpleName() + " " + t.getMessage());
            }
        });
    }

    String appVersion(){try{return activity.getPackageManager().getPackageInfo(activity.getPackageName(),0).versionName;}catch(Exception e){return "";}}
    void publishStatus() {
        if (activity.destroyed || activity.vault == null || !activity.pageReady) return;
        SharedPreferences prefs = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        try {
            int allowN = 0;
            for (String item : prefs.getString("wechat_allow", "").trim().split("[\\s,，]+")) {
                if (!item.trim().isEmpty()) allowN++;
            }
            int kbN = 0;
            MemoryStore ms = new MemoryStore(activity);
            try { kbN = new KnowledgeStore(ms).count(""); } catch (RuntimeException ignored) {} finally { ms.close(); }
            activity.emit("__nativeStatus", new JSONObject()
                    .put("state", prefs.getString("wechat_state", "尚未收到微信连接"))
                    .put("enabled", prefs.getBoolean("wechat_enabled", false))
                    .put("autoSend", prefs.getBoolean("wechat_auto_send", false))
                    .put("ready", activity.vault.ready())
                    .put("connected", prefs.getBoolean("wechat_connected", false))
                    .put("wxver", prefs.getString("wechat_wxver", ""))
                    .put("allowCount", allowN)
                    .put("kbCount", kbN)
                    .put("appVersion", appVersion()));
        } catch (JSONException | RuntimeException ignored) { }
    }

}
