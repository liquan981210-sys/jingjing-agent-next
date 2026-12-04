package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Set;

/** 入站总闸：帧校验、总开关、白名单、去重、斜杠命令、群触发、
 * 关键词过滤、冷却与配额，最后交给 ReplyEngine。 */
final class MessagePipeline {
    private static final String TAG = BridgeServer.TAG;
    private static final int MAX_SEEN = 512;

    private final SharedPreferences prefs;
    /** 斜杠命令与冷却配额。 */
    private final CommandRouter router;
    private final ReplyEngine engine;
    private final EmojiFavorites emojiFavorites;
    /** 外部大脑通道（MaiBot 等）；null 表示这一版没装上这条链路。 */
    private final AgentLink agentLink;
    /** 回复/接话的统一决策器（见 ReplyPolicy）。 */
    private final ReplyPolicy policy;
    /** 连发合并：同会话的多条消息合成一批再跑模型。 */
    private final DebounceBuffer debounce = new DebounceBuffer();
    private final LinkedHashMap<String, Boolean> seen = new LinkedHashMap<>();
    /** talker -> 上次被概率跳过的时间；用于「追问必回」。 */
    private final LinkedHashMap<String, Long> lastChanceSkip = new LinkedHashMap<>();
    private static final long FOLLOW_UP_WINDOW_MS = 300_000L;

    /**
     * talker -> 上次真正进入生成的时间。
     *
     * 用来判断「是不是正在聊」：刚回过话的会话里，对方再发一句就该接，
     * 而不是再掷一次 75% 的骰子——那会变成「第一条回了、第二条装死」。
     */
    private static final long WARM_WINDOW_MS = 180_000L;

    MessagePipeline(SharedPreferences prefs, CommandRouter router, ReplyEngine engine,
                    EmojiFavorites emojiFavorites, AgentLink agentLink) {
        this.prefs = prefs;
        this.router = router;
        this.engine = engine;
        this.emojiFavorites = emojiFavorites;
        this.agentLink = agentLink;
        this.policy = ReplyPolicy.get(prefs);
    }

    void shutdown() {
        debounce.flushAll();
        debounce.shutdown();
    }

    void handle(JSONObject o, boolean isImage) {
        long inboxId = 0L;
        String id = o.optString("id", "");
        String talker = o.optString("talker", "");
        String text = o.optString("text", "");
        String imageData = null;
        String frameType = o.optString("t", "");
        boolean isPat = "pat".equals(frameType);
        if (isPat) {
            if (!prefs.getBoolean("wechat_pat", true)) {
                InboundLog.logIn("[拍一拍]", text, "drop:pat_disabled");
                InboundLog.drop(0L, talker, "pat_disabled");
                return;
            }
            String patText = o.optString("text", "[拍一拍]");
            text = "[拍一拍] " + patText + "（对方拍了拍我）";
        }
        long nowTick = SystemClock.elapsedRealtime();
        policy.onTick(talker, nowTick);
        if (!isPat) policy.onHumanAnswered(talker, nowTick);
        boolean isEmoji = "emoji".equals(frameType);
        String pendingEmojiMd5 = "";
        String pendingEmojiB64 = "";
        String pendingImageB64 = "";
        String pendingImageMime = "";
        if (isEmoji) {
            if (!prefs.getBoolean("wechat_emoji", true)) {
                InboundLog.logIn("[表情包]", text, "drop:emoji_disabled");
                InboundLog.drop(0L, talker, "emoji_disabled");
                return;
            }
            String eb64 = o.optString("b64", "");
            String emd5 = o.optString("md5", "");
            if (!eb64.isEmpty()) {
                String dataUrl = "data:image/jpeg;base64," + eb64;
                if (dataUrl.length() <= ModelClient.MAX_IMAGE_DATA_CHARS) {
                    imageData = dataUrl;
                }
            }
            text = "[表情包" + (emd5.isEmpty() ? "" : " md5=" + emd5) + "]";
            // 只在这里记下候选，真正的收藏放到白名单+去重之后（见下方 emojiFavAfterAuth）
            pendingEmojiMd5 = emd5;
            pendingEmojiB64 = eb64;
        }
        boolean isVoice = "voice".equals(frameType);
        String voiceWav = null;
        String voiceTrans = "";
        if (isVoice) {
            if (!prefs.getBoolean("wechat_voice", true)) {
                InboundLog.logIn("[语音]", text, "drop:voice_disabled");
                InboundLog.drop(0L, talker, "voice_disabled");
                return;
            }
            voiceWav = o.optString("wav", "");
            voiceTrans = o.optString("trans", "").trim();
            if (voiceWav.length() > ModelClient.MAX_VOICE_WAV_CHARS
                    || (voiceWav.length() < 60 && voiceTrans.isEmpty())) {
                InboundLog.logIn("[语音]", text, "drop:invalid_voice");
                InboundLog.drop(0L, talker, "invalid_voice");
                return;
            }
            if (text.isEmpty()) text = voiceTrans.isEmpty() ? "[语音]" : voiceTrans;
        }
        if (isImage) {
            String b64 = o.optString("b64", "");
            if (b64.length() < 64 || b64.length() > ModelClient.MAX_IMAGE_DATA_CHARS) {
                InboundLog.logIn("[图片]", text, "drop:invalid_image");
                InboundLog.drop(0L, talker, "invalid_image");
                return;
            }
            String mime = o.optString("mime", "image/jpeg");
            if (!"image/jpeg".equals(mime) && !"image/png".equals(mime)) {
                InboundLog.logIn("[图片]", text, "drop:invalid_mime");
                InboundLog.drop(0L, talker, "invalid_mime");
                return;
            }
            String dataUrl = "data:" + mime + ";base64," + b64;
            if (dataUrl.length() > ModelClient.MAX_IMAGE_DATA_CHARS) {
                InboundLog.logIn("[图片]", text, "drop:invalid_image");
                InboundLog.drop(0L, talker, "invalid_image");
                return;
            }
            imageData = dataUrl;
            pendingImageB64 = b64;
            pendingImageMime = mime;
            if (text.isEmpty()) text = "[图片]";
        }
        if (id.isEmpty() || id.length() > 300 || talker.isEmpty() || talker.length() > 150
                || text.isEmpty() || text.length() > 4000) {
            InboundLog.logIn(text, text, "drop:invalid");
            InboundLog.drop(0L, talker, "invalid");
            return;
        }
        Set<String> allowed = InboundWhitelist.allowedEntries(prefs.getString("wechat_allow", ""));
        final String account = o.optString("account", "");
        if (!InboundWhitelist.allowHit(allowed, account, talker)) {
            InboundLog.logIn(text, text, "drop:whitelist_miss");
            InboundLog.drop(0L, talker, "whitelist_miss");
            return;
        }
        synchronized (seen) {
            if (seen.containsKey(id)) {
                InboundLog.logIn(text, text, "drop:duplicate");
                InboundLog.drop(0L, talker, "duplicate");
                return;
            }
            seen.put(id, Boolean.TRUE);
            if (seen.size() > MAX_SEEN) seen.remove(seen.keySet().iterator().next());
        }
        // 总闸只在这里算一次房间身份，后续分支统一用 room，不再传 account+talker 裸串
        final RoomSession room = RoomRegistry.getOrCreate(account, talker);
        {
        }

        // 白名单已通过：从这里开始每条消息都进「最近消息流水」，
        // 之后不管是被规则跳过还是真的回了，都能在控制中心看到，不再「漏消息」。
        String triggerKind = isPat ? "拍一拍" : (isVoice ? "语音" : (isImage ? "图片" : (isEmoji ? "表情" : "私聊")));
        String initSender = o.optString("sender", "").trim();
        inboxId = InboxStore.recordDetail(talker, initSender, triggerKind, text);
        ChatLog.recv(talker, text, isImage);

        // 情绪：帧合法、白名单命中、去重之后在这里统一喂一次（各分支都不再重复调用）。
        // 群消息的 "wxid:\n正文" 前缀不影响关键词命中；异常一律吞掉，不影响主流程。
        try {
            EmotionEngine.observe(prefs, talker, text);
        } catch (Throwable ignored) {}

        // 到这里才真正收藏：帧合法 + 白名单命中 + 未重复
        if (isEmoji && !pendingEmojiMd5.isEmpty()) {
            InboundSide.favoriteEmoji(emojiFavorites, prefs, talker, pendingEmojiMd5, pendingEmojiB64, o);
        }

        String body = text;
        String sender = initSender;
        if (isPat) {
            String patFrom = o.optString("from", "").trim();
            if (!patFrom.isEmpty()) sender = patFrom;
        }
        if (sender.isEmpty()) sender = talker;
        String cmd = CommandRouter.command(body);
        if (cmd != null && router.handle(cmd, CommandRouter.strip(body), id, talker, account, sender)) {
            InboxStore.markReply(inboxId, talker, "[指令已执行]", InboxStore.STATE_REPLIED,
                    "本地指令", "", "", 0L, null);
            InboundLog.logIn(text, body, "command");
            return;
        }
        if (!prefs.getBoolean("wechat_enabled", false)) {
            InboundLog.logIn(text, body, "drop:disabled");
            InboundLog.drop(inboxId, talker, "disabled");
            return;
        }
        boolean groupTalker /* 是否群聊会话 */ = talker.endsWith("@chatroom");
        if (groupTalker && !prefs.getBoolean("wechat_reply_group", true)) {
            InboundLog.logIn(text, body, "drop:group_off");
            InboundLog.drop(inboxId, talker, "group_off");
            return;
        }
        if (!groupTalker && !prefs.getBoolean("wechat_reply_private", true)) {
            InboundLog.logIn(text, body, "drop:private_off");
            InboundLog.drop(inboxId, talker, "private_off");
            return;
        }
        ChatRuleStore.Rule chatRule = ChatRuleStore.get(prefs, talker);
        if (ChatRuleStore.MODE_OFF.equals(chatRule.mode)) {
            InboundLog.logIn(text, body, "drop:chat_muted");
            InboundLog.drop(inboxId, talker, "chat_muted");
            return;
        }

        // 图片进「最近一张图」缓存（已确认总闸开且非静音群，且绑定发送者 wxid，防止 A 的图塞给 B）
        if (isImage && !pendingImageB64.isEmpty()) {
            String imgOwner = sender;
            if (talker.endsWith("@chatroom") && imgOwner.equals(talker)) {
                int sp = body.indexOf(":\n");
                if (sp >= 1) imgOwner = body.substring(0, sp).trim();
            }
            RecentImageCache.put(talker, imgOwner, pendingImageB64, pendingImageMime,
                    SystemClock.elapsedRealtime());
            Log.i(TAG, "recent_img_saved talker=" + talker + " owner=" + imgOwner
                    + " b64=" + pendingImageB64.length());
        }

        boolean groupAutoJoin = false;
        if (talker.endsWith("@chatroom") && !isPat) {
            // 群消息一般带「wxid_xxx:\n正文」前缀，提取真实发送者；即使没有前缀也照常走严格判定
            boolean quoteSelf = o.optBoolean("quoteSelf", false);
            boolean atSelf = o.optBoolean("atSelf", false);
            boolean atOtherOnly = o.optBoolean("atOtherOnly", false);
            String quoted = o.optString("quote", "");
            int split = body.indexOf(":\n");
            String who = split >= 1 ? body.substring(0, split).trim() : "";
            String rest = split >= 1 ? body.substring(split + 2) : body;
            if (!who.isEmpty()) sender = who;
            boolean quoteTrigger = quoteSelf && prefs.getBoolean("wechat_group_quote_trigger", false);
            if (atSelf) {
                triggerKind = quoteSelf ? "引用+@点名" : "@点名";
                rest = CommandRouter.stripMentions(rest);
                if (quoteSelf && quoted != null && !quoted.trim().isEmpty()) {
                    rest = "（引用了你说的：" + quoted.trim() + "）" + rest;
                }
                if (rest.isEmpty()) {
                    long age = RecentImageCache.ageOf(talker, sender, SystemClock.elapsedRealtime());
                    boolean hasPic = isImage || (age >= 0 && age <= 15_000L)
                            || RecentImageCache.hasPending(talker, SystemClock.elapsedRealtime(), 10_000L);
                    if (hasPic) {
                        rest = "看看这张图";
                    } else {
                        InboxStore.updateMeta(inboxId, sender, triggerKind);
                        InboxStore.updateText(inboxId, body);
                        InboundLog.logIn(text, body, "drop:group_at_empty");
                        InboundLog.drop(inboxId, talker, "group_at_empty");
                        return;
                    }
                }
                Log.i(TAG, "at_self talker=" + talker + " sender=" + sender + " len=" + rest.length());
            } else if (atOtherOnly) {
                triggerKind = "@别人";
                InboxStore.updateMeta(inboxId, sender, triggerKind);
                InboxStore.updateText(inboxId, rest);
                if (AmbientContext.enabled(prefs)) {
                    AmbientContext.record(talker, sender, rest);
                    Log.i(TAG, "ambient_rec talker=" + talker + " len=" + rest.length());
                }
                InboundLog.logIn(text, body, "drop:group_at_other");
                InboundLog.drop(inboxId, talker, "group_at_other");
                return;
            } else if (quoteTrigger) {
                triggerKind = "引用";
                if (quoted != null && !quoted.trim().isEmpty()) {
                    rest = "（引用了你说的：" + quoted.trim() + "）" + rest;
                }
                Log.i(TAG, "quote_reply quote_len=" + (quoted == null ? 0 : quoted.length()));
            } else {
                Set<String> selfNames = InboundSide.collectSelfNames(prefs, o.optString("selfNick", ""));
                String gated = CommandRouter.groupBody(rest,
                        prefs.getString("wechat_trigger", CommandRouter.DEFAULT_TRIGGER), selfNames);
                if (gated == null) {
                    // 先记背景（热聊判定要看最近消息数）
                    if (AmbientContext.enabled(prefs)) {
                        AmbientContext.record(talker, sender, rest);
                        Log.i(TAG, "ambient_rec talker=" + talker + " len=" + rest.length());
                    }
                    if (GroupWindows.groupAtWindowHit(prefs, talker, sender)) {
                        // @ 之后 N 秒内的后续消息：免 @ 直接接，不掷概率
                        triggerKind = "艾特后接续";
                        groupAutoJoin = true;
                        InboxStore.updateMeta(inboxId, sender, triggerKind);
                        InboxStore.updateText(inboxId, rest);
                        Log.i(TAG, "group_at_window_hit talker=" + talker + " sender=" + sender + " rest_len=" + (rest == null ? 0 : rest.length()));
                    } else if (policy.decideJoin(talker, sender, rest,
                            SystemClock.elapsedRealtime()) == ReplyPolicy.Decision.JOIN) {
                        // 热聊主动接话：不 @ 也参与（受概率/冷却/热聊阈值约束）
                        triggerKind = "热聊接话";
                        groupAutoJoin = true;
                        InboxStore.updateMeta(inboxId, sender, triggerKind);
                        InboxStore.updateText(inboxId, rest);
                        Log.i(TAG, "group_active_hit talker=" + talker + " sender=" + sender);
                    } else {
                        triggerKind = quoteSelf ? "引用(未点名)" : "群聊未点名";
                        InboxStore.updateMeta(inboxId, sender, triggerKind);
                        InboxStore.updateText(inboxId, rest);
                        InboundLog.logIn(text, body, "drop:group_prefix_miss");
                        InboundLog.drop(inboxId, talker, "group_prefix_miss");
                        return;
                    }
                } else {
                    triggerKind = "触发词/@";
                    if (quoteSelf && quoted != null && !quoted.trim().isEmpty()) {
                        rest = "（引用了你说的：" + quoted.trim() + "）" + gated;
                    } else {
                        rest = gated;
                    }
                }
            }
            InboxStore.updateMeta(inboxId, sender, triggerKind);
            InboxStore.updateText(inboxId, rest);
            if ("@点名".equals(triggerKind) || "引用+@点名".equals(triggerKind)
                    || "引用".equals(triggerKind) || "触发词/@".equals(triggerKind)) {
                GroupWindows.noteAddressed(talker, sender);
            }
            // 兜底：窗口/热聊接话时 rest 可能被剥空（纯@/纯前缀），回退到全文，别把空串喂给模型
            if (rest == null || rest.trim().isEmpty()) rest = body;
            body = rest;
            if (body == null || body.trim().isEmpty()) body = text;
            // 窗口/热聊接话：给本轮打内部标记，ReplyEngine 识别后不 @ 人（标记不进模型）
            if (groupAutoJoin) body = "\u0001NOAT\u0001" + body;
            cmd = CommandRouter.command(body);
            if (cmd != null && router.handle(cmd, CommandRouter.strip(body), id, talker, account, sender)) {
                InboxStore.markReply(inboxId, talker, "[指令已执行]", InboxStore.STATE_REPLIED,
                        "本地指令", "", "", 0L, null);
                InboundLog.logIn(text, body, "command");
                if (AmbientContext.enabled(prefs)) AmbientContext.record(talker, sender, body);
                return;
            }
        } else {
            InboxStore.updateMeta(inboxId, sender, triggerKind);
        }

        String blockedWord = SafetyFilter.hit(
                SafetyFilter.words(prefs.getString("wechat_block_words", "")), body);
        if (blockedWord != null) {
            InboundLog.logIn(text, body, "drop:blocked_in");
            InboundLog.drop(inboxId, talker, "blocked_in");
            return;
        }

        // 夜间免打扰：没人叫就睡；但群里被 @ 到了还是会应一声（像真人）。
        // 能走到这里的群消息一定是点名了我的，没点名的早在上面就 return 了。
        if (prefs.getBoolean("wechat_quiet_on", true)) {
            int qs = prefs.getInt("wechat_quiet_start", 1);
            int qe = prefs.getInt("wechat_quiet_end", 8);
            int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
            boolean quiet = (qs <= qe) ? (hour >= qs && hour < qe) : (hour >= qs || hour < qe);
            boolean mentionedInGroup = talker.endsWith("@chatroom") && !isPat;
            boolean allowMention = prefs.getBoolean("wechat_quiet_allow_mention", true);
            if (quiet && !(mentionedInGroup && allowMention)) {
                InboundLog.logIn(text, body, "drop:quiet_hours");
                InboundLog.drop(inboxId, talker, "quiet_hours");
                return;
            }
        }

        long now = SystemClock.elapsedRealtime();
        if (isPat) {
            // 群里拍一拍同样走冷却/配额，防止群友连拍刷屏；私聊保持拍一下回一下
            if (talker.endsWith("@chatroom")) {
                int patCd = InboundLog.clamp(prefs.getInt("wechat_cooldown_sec", CommandRouter.DEFAULT_COOLDOWN_SEC), 0, 3600);
                int patQt = InboundLog.clamp(prefs.getInt("wechat_daily_quota", CommandRouter.DEFAULT_DAILY_QUOTA), 0, 1000);
                String patBlocked = router.admit(talker, sender, patCd, patQt);
                if (patBlocked != null) {
                    InboundLog.logIn(text, body, "drop:" + patBlocked);
                    InboundLog.drop(inboxId, talker, patBlocked);
                    return;
                }
            }
            // 连拍计数（按 talker|sender，90 秒内连续被同一个人拍会递进；超过 90 秒清零）
            String patHint = InboundSide.recordPatStreak(talker, sender, now);
            String patInput = patHint.isEmpty() ? body : (body + "\n" + patHint);
            InboundLog.logIn(text, patInput, "model");
            boolean sendPat = prefs.getBoolean("wechat_auto_send", false);
            // 拍一拍在 MaiBot 的协议里没有对应消息段；agent 模式下不编造文本塞给它。
            if (agentLink != null && agentLink.canForward()) {
                InboxStore.markSkip(inboxId, talker, "拍一拍不由外部大脑处理");
                InboundLog.logIn(text, patInput, "drop:maibot_pat");
                return;
            }
            engine.enqueue(room, id, sender, patInput, now, sendPat, null, null, null,
                    false, inboxId);
            return;
        }
        int cooldown = InboundLog.clamp(prefs.getInt("wechat_cooldown_sec", CommandRouter.DEFAULT_COOLDOWN_SEC), 0, 3600);
        int quota = InboundLog.clamp(prefs.getInt("wechat_daily_quota", CommandRouter.DEFAULT_DAILY_QUOTA), 0, 1000);

        // 群里「先发图、后 @」：本条没带图就从同一发送者 15 秒内的最近一张图里补。
        // 严禁把 A 76 秒前发的图塞给 B！
        if (imageData == null && talker.endsWith("@chatroom")
                && prefs.getBoolean("wechat_recent_image_on", true)) {
            long age = RecentImageCache.ageOf(talker, sender, SystemClock.elapsedRealtime());
            if (age >= 0 && age <= 15_000L) {
                RecentImageCache.Cached recent = RecentImageCache.peek(talker, sender, SystemClock.elapsedRealtime());
                if (recent != null) {
                    imageData = "data:" + recent.mime + ";base64," + recent.b64;
                    Log.i(TAG, "recent_img_hit talker=" + talker + " sender=" + sender
                            + " age_ms=" + age + " b64=" + recent.b64.length());
                }
            }
        }

        // 群里刚报过「图在路上」而本条没带图 → 让生成线程等一等，别急着回「没看到图」
        boolean waitRecentImage = imageData == null && talker.endsWith("@chatroom")
                && prefs.getBoolean("wechat_recent_image_on", true)
                && RecentImageCache.hasPending(talker, SystemClock.elapsedRealtime(), 10_000L);

        // 语音只有一个 wav，没法合并，直接走原路径（含概率判断）
        if (voiceWav != null) {
            if (!talker.endsWith("@chatroom")
                    && policy.decideReply(talker, sender, body, now) == ReplyPolicy.Decision.OBSERVE) {
                InboundLog.logIn(text, body, "drop:chance_skip");
                InboundLog.drop(inboxId, talker, "chance_skip");
                return;
            }
            String blocked = router.admit(talker, sender, cooldown, quota);
            if (blocked != null) {
                InboundLog.logIn(text, body, "drop:" + blocked);
                InboundLog.drop(inboxId, talker, blocked);
                return;
            }
            boolean send = prefs.getBoolean("wechat_auto_send", false);
            if (!forwardToAgent(id, account, talker, sender, o.optString("nick", ""), body, imageData)) {
                InboundLog.logIn(text, body, "model");
                engine.enqueue(room, id, sender, body, now, send, imageData, voiceWav, voiceTrans,
                        waitRecentImage, inboxId);
                policy.onBotSpoke(talker, now);
            }
            return;
        }

        // ---- 防抖合并 ----
        // 私聊回复概率、冷却与配额全部推迟到 flush 回调里：合并成一批再掷一次，避免「第一条过骰进桶、第二条记 skip、实际又回了」的矛盾。
        final String fAccount = account;
        final String fNick = o.optString("nick", "");
        final String fTalker = talker;
        final int fCooldown = cooldown;
        final int fQuota = quota;
        final boolean urgent = talker.endsWith("@chatroom") && o.optBoolean("atSelf", false);
        final DebounceBuffer.Item item = new DebounceBuffer.Item(
                id, talker, sender, body, imageData, waitRecentImage, inboxId, urgent);
        debounce.submit(account, talker, item, prefs, batch -> {
            long at = SystemClock.elapsedRealtime();
            String merged = batch.text();
            // maibot 模式下节奏归麦麦（它自己有查看概率与防抖），本地不再叠一层概率闸门
            boolean externalBrain = agentLink != null && agentLink.canForward();
            // 私聊由 ReplyPolicy 决定要不要回；群消息已在上面过 @/窗口/接话三重门，
            // 这里不再叠一层概率，否则会被二次随机丢掉。
            boolean needsPolicy = !externalBrain && !fTalker.endsWith("@chatroom");
            if (needsPolicy && policy.decideReply(fTalker, batch.last().sender, merged, at)
                    == ReplyPolicy.Decision.OBSERVE) {
                for (DebounceBuffer.Item it : batch.items) {
                    InboxStore.markSkip(it.inboxId, fTalker, ChatLog.reasonCn("chance_skip"));
                }
                ChatLog.skip(fTalker, "chance_skip");
                InboundLog.logIn(merged, merged, "drop:chance_skip");
                return;
            }
            String blocked = externalBrain ? null : router.admit(fTalker, batch.last().sender, fCooldown, fQuota);
            if (blocked != null) {
                for (DebounceBuffer.Item it : batch.items) {
                    InboxStore.markSkip(it.inboxId, fTalker, "批量跳过：" + blocked);
                }
                ChatLog.skip(fTalker, blocked);
                InboundLog.logIn(merged, merged, "drop:" + blocked);
                return;
            }
            int n = batch.items.size();
            if (n > 1) {
                // 被合并的几条单独标掉，别让消息流水一直显示「待回复」
                for (int i = 0; i < n - 1; i++) {
                    InboxStore.markSkip(batch.items.get(i).inboxId, fTalker, "已并入后一条");
                }
            }
            boolean send = prefs.getBoolean("wechat_auto_send", false);
            if (!forwardToAgent(batch.last().id, fAccount, fTalker, batch.last().sender, fNick, merged, batch.imageData())) {
                InboundLog.logIn(merged, merged, n > 1 ? "model(合并" + n + "条)" : "model");
                engine.enqueue(RoomRegistry.getOrCreate(fAccount, fTalker), batch.last().id, batch.last().sender, merged, at,
                        send, batch.imageData(), null, null, batch.waitRecentImage(), batch.last().inboxId);
                policy.onBotSpoke(fTalker, at);
            }
        });
    }

    /** 转发给外部大脑；返回 true 表示已接手，本地引擎不再回。 */
    private boolean forwardToAgent(String id /* 消息键 */, String account /* 账号 */, String talker /* 会话 */,
                                   String sender /* 发送者 */, String nick /* 昵称 */,
                                   String text /* 正文 */, String imageData /* 图片载荷 */) {
        if (agentLink == null) return false;
        return InboundSide.forwardToAgent(agentLink, id, account, talker, sender, nick, text, imageData);
    }
}
