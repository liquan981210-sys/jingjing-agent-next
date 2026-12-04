package fun.sdansku.jingjing;

import android.os.SystemClock;
import android.util.Log;


import java.util.List;

/** 准备模型配置、语音输入、记忆和群上下文，不执行正式正文发送。 */
final class ReplyPreparation {
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 为一轮生成准备配置、记忆和可用表情，不在此处发送回复。 */
    static boolean prepare(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */) {
            task.vault = new ConfigVault(task.context);
            ConfigVault.Snapshot loadedConfig /* 从密钥库读取的模型配置 */;
            try {
                loadedConfig = task.vault.snapshot();
            } catch (RuntimeException credentialError /* 密钥读取异常 */) {
                loadedConfig = null;
            }
            if (loadedConfig == null || loadedConfig.endpoint == null
                    || loadedConfig.endpoint.trim().isEmpty()
                    || loadedConfig.model == null || loadedConfig.model.trim().isEmpty()
                    || loadedConfig.apiKey == null || loadedConfig.apiKey.isEmpty()) {
                Log.i(TAG, "gen_skip: config_missing");
                InboxStore.markFailed(task.inboxId, task.talker, "未配置模型");
                task.host.status("收到允许会话消息 · 请先保存模型配置");
                return false;
            }
            task.config = loadedConfig;
            if (SystemClock.elapsedRealtime() - task.at > 60_000L) {
                Log.i(TAG, "gen_skip: stale");
                InboxStore.markFailed(task.inboxId, task.talker, "排队已过期");
                task.host.status("排队消息已过期 · 未生成");
                return false;
            }
            task.before = task.host.prefs();
            // 远程工具箱清单到点才刷新（10 分钟）；失败只记日志，不影响本轮回复
            try {
                RemoteTools.refreshIfStale(task.context, task.before);
            } catch (Throwable ignored) {
            }
            // 插件事件 image.in：收到图片并进入处理时推一次。
            // 说明：image.in 本来想在 WechatHook（微信进程）图片提交处推，但那里拿不到模块的
            // agent_config prefs（跨进程 MODE_PRIVATE），所以落在有 prefs 的这一侧；
            // 开关 wechat_events_on 默认关，关着时 pushEvent 内部直接 return。
            if (task.imageData != null) {
                try {
                    org.json.JSONObject ev /* 插件事件载荷 */ = new org.json.JSONObject();
                    ev.put("talker", task.talker);
                    RemoteTools.pushEvent(task.before, RemoteTools.EV_IMAGE_IN, ev);
                } catch (Throwable ignored) {
                }
            }
            // 占位句只在模型真要用慢工具时才发（见 onSlowTool），不再每轮无脑发
            task.said =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            task.fast = task.before.getBoolean("wechat_fast_mode", true);
            if (!task.before.getBoolean("wechat_enabled", false)) {
                Log.i(TAG, "drop: disabled");
                InboxStore.markSkip(task.inboxId, task.talker, "总开关关闭");
                return false;
            }
            if (!InboundWhitelist.allowHit(
                    InboundWhitelist.allowedEntries(task.before.getString("wechat_allow", "")),
                    task.account, task.talker)) {
                Log.i(TAG, "drop: whitelist_miss");
                InboxStore.markSkip(task.inboxId, task.talker, "不在白名单");
                return false;
            }
            task.scope = task.room != null ? task.room.scope() : ScopeKey.of(task.account, task.talker);
            task.host.status("允许会话正在生成回复");
            task.isVoiceTurn = task.voiceWav != null;
            if (task.isVoiceTurn) {
                String sttEp /* 语音识别接口 */ = task.before.getString("stt_endpoint", "").trim();
                String sttMd /* 语音识别模型 */ = task.before.getString("stt_model", "").trim();
                String transcript /* 语音识别后的文字 */ = "";
                String sttErrMsg /* 转写异常摘要 */ = "";
                if (!sttEp.isEmpty() && !sttMd.isEmpty() && !task.voiceWav.isEmpty()) {
                    try {
                        byte[] wav /* 解码后的语音数据 */ = android.util.Base64.decode(task.voiceWav, android.util.Base64.DEFAULT);
                        String vKey /* 语音接口密钥引用 */ = task.vault.voiceKeyOrPrimary();
                        transcript = ModelSpeech.transcribeAudio(sttEp, vKey, sttMd, wav);
                        Log.i(TAG, "stt_ok chars=" + transcript.length());
                    } catch (Exception sttErr /* 语音识别异常 */) {
                        sttErrMsg = sttErr.getClass().getSimpleName()
                                + (sttErr.getMessage() == null ? "" : (": " + sttErr.getMessage()));
                        Log.w(TAG, "stt_fail " + sttErrMsg);
                    }
                }
                if (transcript.isEmpty() && task.voiceTrans != null && !task.voiceTrans.isEmpty()) {
                    transcript = task.voiceTrans;
                    Log.i(TAG, "stt_fallback_wechat chars=" + transcript.length());
                }
                if (transcript.isEmpty()) {
                    Log.i(TAG, "drop: stt_unavailable");
                    InboxStore.markFailed(task.inboxId, task.talker, "语音转写失败",
                            sttErrMsg.isEmpty() ? "未配置 STT 接口且微信未提供转写" : sttErrMsg,
                            sttMd, "stt", System.currentTimeMillis() - task.genStartMs, null);
                    task.host.status("收到语音消息 · 请先在设置里配置 STT 接口");
                    return false;
                }
                if (SafetyFilter.hit(SafetyFilter.words(task.before.getString("wechat_block_words", "")), transcript) != null) {
                    Log.i(TAG, "drop: blocked_in (voice)");
                    InboxStore.markSkip(task.inboxId, task.talker, "语音命中屏蔽词");
                    return false;
                }
                task.question = "[语音消息] " + transcript;
            }
            task.chatRule = ChatRuleStore.get(task.before, task.talker);
            task.effectivePersona = (task.chatRule != null && !task.chatRule.persona.isEmpty())
                    ? task.chatRule.persona : task.config.persona;
            task.effectiveSend = ChatRuleStore.MODE_AUTO.equals(task.chatRule.mode) ? true
                    : (ChatRuleStore.MODE_PREVIEW.equals(task.chatRule.mode) ? false : task.send);
            String kb /* 本地知识召回块 */ = KnowledgeStore.recallBlock(task.memory, task.question, task.scope);
            task.input = kb + task.memoryOps.recall(task.memory, task.scope, task.question, task.config);
            task.memRef = task.memory;
            task.scopeRef = task.scope;
            task.tagsHint = MediaLibrary.tagsSummary(task.context);
            task.imgEp = task.before.getString("image_gen_endpoint", "").trim();
            task.imgModel = task.before.getString("image_gen_model", "").trim();
            task.hasImgGen = !task.imgEp.isEmpty() && !task.imgModel.isEmpty();
            task.allowImgSend = task.effectiveSend && task.before.getBoolean("wechat_enabled", false)
                    && (ChatRuleStore.MODE_AUTO.equals(task.chatRule.mode) || task.before.getBoolean("wechat_auto_send", false));
            task.questionRef = task.question;

            // ---- 表情发送概率：每轮掷一次骰子，命中才把 send_emoji 工具交给模型 ----
            // 拍一拍例外：被拍时表情几乎就是反应本身（参考 Cora 那种「拍拍 + 配图」），
            // 所以拍一拍场景强制开放表情工具，不再掷骰子。
            task.isPatTurn = task.question.startsWith("[拍一拍]");
            task.emojiChance = EmojiSendPolicy.clampChance(
                    task.before.getInt("wechat_emoji_send_chance", EmojiSendPolicy.DEFAULT_CHANCE));
            task.emojiDebug = task.before.getBoolean("wechat_emoji_send_debug", false);
            java.util.List<String> emojiPool /* 当前任务表情候选集合 */ = new java.util.ArrayList<>();
            if (task.allowImgSend && (task.emojiChance > 0 || task.isPatTurn)) {
                StringBuilder _emojiCtx /* 表情语义匹配的本轮上下文 */ = new StringBuilder(task.question == null ? "" : task.question);
                try {
                    String _amb /* 当前群背景摘要 */ = AmbientContext.render(task.talker, task.before,
                            InboundSide.collectSelfNamesStatic(task.before));
                    if (_amb != null && !_amb.trim().isEmpty()) _emojiCtx.append(' ').append(_amb);
                    String _dom /* 当前主情绪 */ = EmotionEngine.dominant(task.talker);
                    if (_dom != null && !_dom.isEmpty() && !"平静".equals(_dom)) _emojiCtx.append(' ').append(_dom);
                } catch (Throwable ignored) {}
                emojiPool = task.media.buildEmojiPool(task.before, _emojiCtx.toString());
            }
            task.emojiHit = task.allowImgSend && !emojiPool.isEmpty()
                    && (task.isPatTurn || EmojiSendPolicy.roll(task.emojiChance, ReplyDelivery.EMOJI_ROLL));
            task.emojiPoolRef = emojiPool;
            task.emojiHint = task.emojiHit ? task.media.buildEmojiHint(emojiPool) : "";
            task.emojiSentByModel =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            // 本轮是否已经有「真的落地」的副作用工具（发图/表情/拍/@/撤回/生图/技能…）。
            // 主模型失败时若为 true 就绝不重跑：重跑会把同一件事再做一遍。
            // 纯读工具（search_memory/kb/web/chat_history…）不置位，仍然可以安全重试。
            task.sideEffectFired =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            if (task.emojiDebug || task.emojiHit) {
                Log.i(TAG, "emoji_roll chance=" + task.emojiChance + " pool=" + emojiPool.size()
                        + " hit=" + task.emojiHit + " pat=" + task.isPatTurn + " debug=" + task.emojiDebug);
            }

        return true;
    }
    /** 注入当前会话背景与成员称呼，读取仍经任务门禁。 */
    static void context(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */) {
            task.backup = null;
            try { task.backup = task.vault.backupSnapshot(); } catch (RuntimeException ignored) {}
            task.backupReady = task.backup != null
                    && !task.backup.endpoint.trim().isEmpty()
                    && !task.backup.model.trim().isEmpty()
                    && !task.backup.apiKey.isEmpty();

            task.history = task.store.history(task.scope);
            // 群聊：把「别人没点名我时说的话」当背景一起给，才接得上话
            task.ambient = "";
            // 群聊：wxid 一律翻成昵称，否则模型根本认不清谁是谁
            java.util.Map<String, String> nameMap /* 真实成员标识到显示名映射 */ = null;
            String selfWxid /* 当前任务机器人微信身份 */ = task.account;
            java.util.Set<String> selfNames /* 当前机器人显示名集合 */ = InboundSide.collectSelfNamesStatic(task.host.prefs());
            if (task.talker.endsWith("@chatroom")) {
                nameMap = SpeakerResolver.buildNameMap(task.context, task.talker, selfWxid);
                SpeakerResolver.fillFromRoom(task.talker,
                        (k, t, kw, lim) -> task.host.dbQuery(k, t, kw, lim), nameMap);
                Log.i(TAG, "speaker_map n=" + nameMap.size()
                        + " speaker=" + SpeakerResolver.display(task.sender, nameMap));
            }
            if (task.talker.endsWith("@chatroom") && AmbientContext.enabled(task.host.prefs())) {
                String rawAmbient /* 未替换成员名的群背景 */ = AmbientContext.render(task.talker, task.host.prefs(), selfNames);
                task.ambient = nameMap == null ? rawAmbient
                        : SpeakerResolver.renderAmbient(rawAmbient, nameMap, selfNames);
                if (!task.ambient.isEmpty()) {
                    Log.i(TAG, "ambient_inject lines=" + task.ambient.split("\n").length
                            + " len=" + task.ambient.length());
                }
            }
            // 当前这句话也标上说话人，让模型知道「这是谁在跟我说」
            if (task.talker.endsWith("@chatroom") && nameMap != null && task.input != null
                    && !task.input.startsWith("[场景]")) {
                String nick /* 机器人显示名称 */ = task.host.prefs().getString("wechat_detected_nick", "");
                String scene /* 群会话场景提示 */ = SpeakerResolver.sceneLine(nick, "", task.sender, nameMap, selfWxid);
                task.input = scene + "\n" + SpeakerResolver.annotate(task.sender, task.input, nameMap, selfNames, selfWxid);
                Log.i(TAG, "speaker_annotated len=" + task.input.length());
            }
            // 拍一拍：把 ${wxid} 里的发起人换成群昵称，模型才知道该叫谁（参考真人那种「稻草人 你又补一拍？」）
            if (task.talker.endsWith("@chatroom") && nameMap != null && task.input != null
                    && task.input.contains("[拍一拍]")) {
                int beforeLen /* 替换身份标记前长度 */ = task.input.length();
                task.input = ReplyPrompt.replacePatWxid(task.input, nameMap, selfNames, selfWxid);
                Log.i(TAG, "pat_name_annotated from=" + beforeLen + " to=" + task.input.length());
            }
            // 情绪注入：把该会话此刻的心情接在 ambient 后面（没有显著情绪时什么都不加）。
            // ambient 是局部可变 String，主模型与备用模型都用这同一份。
            try {
                String _emo /* 当前会话情绪提示 */ = EmotionEngine.render(task.host.prefs(), task.talker);
                if (_emo != null && !_emo.isEmpty()) {
                    task.ambient = task.ambient == null || task.ambient.isEmpty() ? _emo : (task.ambient + "\n" + _emo);
                }
            } catch (Throwable ignored) {}
            // 场景化提示：群里短、私聊可长；并按内容先判断该用什么语气（不额外调模型）
            try {
                String hint /* 当前语气和长度提示 */ = ReplyPrompt.sceneHint(task.talker, task.input);
                if (hint != null && !hint.isEmpty()) {
                    task.ambient = task.ambient == null || task.ambient.isEmpty() ? hint : (task.ambient + "\n" + hint);
                }
            } catch (Throwable ignored) {}
    }

}
