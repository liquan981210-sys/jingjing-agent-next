package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;



/** 完整过滤最终正文，再选择唯一可确认的文本或语音发送通道。 */
final class ReplyDelivery {
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 表情候选随机源，保持已有发送概率行为。 */
    static final java.util.Random EMOJI_ROLL = new java.util.Random();
    /** 完整回复清洗、发布和尾段处理，不绕过任务门禁。 */
    static void finish(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */) throws Exception {
            long genDurMs /* 本轮生成总耗时 */ = System.currentTimeMillis() - task.genStartMs;
            if (task.silent || task.bubblesSent > 0) {
                // 结构化交付：气泡已发 / 明确沉默 → 不再走裸文本发送
                task.completed = true;
                InboxStore.markReply(task.inboxId, task.talker, task.answer, InboxStore.STATE_QUEUED,
                        task.silent ? "模型选择沉默" : ("结构化交付已发送 " + task.bubblesSent + " 条"),
                        task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                Diag.log(TAG, "structured_delivery silent=" + task.silent + " bubbles=" + task.bubblesSent);
                task.host.onReplyFinished();
                return;
            }
            Diag.log(TAG, "legacy_text_fallback len=" + (task.answer == null ? 0 : task.answer.length()));
            String outWord /* 完整回答命中的屏蔽词 */ = SafetyFilter.hit(
                    SafetyFilter.words(task.host.prefs().getString("wechat_block_words", "")), task.answer);
            if (outWord != null) {
                Log.i(TAG, "blocked_out id=" + task.id + " len=" + task.answer.length());
                InboxStore.markFailed(task.inboxId, task.talker, "回复命中屏蔽词",
                        "命中词汇：" + outWord + "\n原回复：" + task.answer,
                        task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("回复命中屏蔽词 · 未发送");
                return;
            }
            // 出站清洗：模型在 tool_choice=none 时可能把内部工具标记当正文吐出来
            String cleaned /* 移除内部标记后的正文 */ = ReplyOutputPolicy.clean(task.answer);
            if (!cleaned.equals(task.answer)) {
                Log.i(TAG, "outbound_clean from=" + task.answer.length() + " to=" + cleaned.length());
                task.answer = cleaned;
            }
            if (task.answer.isEmpty()) {
                Log.i(TAG, "outbound_empty skip_send");
                InboxStore.markReply(task.inboxId, task.talker, "", InboxStore.STATE_PREVIEW,
                        "模型只输出了内部标记，已丢弃", task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("本轮回复为空，已跳过发送");
                return;
            }
            // 插件事件 reply.before：真正发出前允许服务端改写正文。
            // 开关 wechat_events_on 默认关，关着时 eventReplyBefore 内部直接返回 null，行为和之前完全一致。
            try {
                String ov /* 插件改写结果 */ = RemoteTools.eventReplyBefore(task.host.prefs(), task.talker, task.answer);
                if (ov != null && !ov.trim().isEmpty()) {
                    Log.i(TAG, "reply_before_override from=" + task.answer.length() + " to=" + ov.length());
                    task.answer = ReplyOutputPolicy.choose(task.answer, ov);
                }
            } catch (Throwable ignored) {
            }
            // Plugin output is untrusted. Re-run the complete outbound checks before
            // it can enter conversation memory, the preview, TTS, or the send queue.
            String finalCleaned /* 插件改写后再次清洗的正文 */ = ReplyOutputPolicy.clean(task.answer);
            if (!finalCleaned.equals(task.answer)) {
                Log.i(TAG, "reply_before_clean from=" + task.answer.length() + " to=" + finalCleaned.length());
            }
            task.answer = finalCleaned;
            if (task.answer.isEmpty()) {
                Log.i(TAG, "reply_before_empty skip_save_send");
                InboxStore.markReply(task.inboxId, task.talker, "", InboxStore.STATE_PREVIEW,
                        "回复改写后只剩内部标记，已丢弃", task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("回复改写后为空，已跳过");
                return;
            }
            String finalBlockedWord /* 最终正文命中的屏蔽词 */ = SafetyFilter.hit(
                    SafetyFilter.words(task.host.prefs().getString("wechat_block_words", "")), task.answer);
            if (finalBlockedWord != null) {
                Log.i(TAG, "reply_before_blocked id=" + task.id + " len=" + task.answer.length());
                InboxStore.markFailed(task.inboxId, task.talker, "回复改写后命中屏蔽词",
                        "命中词汇：" + finalBlockedWord,
                        task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("回复改写后命中屏蔽词 · 未发送");
                return;
            }
            if ("too_long".equals(ReplyOutputPolicy.reject(task.answer,
                    task.host.prefs().getString("wechat_block_words", "")))) {
                InboxStore.markReply(task.inboxId, task.talker, task.answer, InboxStore.STATE_PREVIEW,
                        "超过 2000 字上限 · 仅保留预览", task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("回复超过微信发送上限 · 已保留预览");
                return;
            }
            Log.i(TAG, "gen_ok id=" + task.id + " len=" + task.answer.length());
            task.summaryConfig = task.config;

            // 预览与策略状态也属于本轮副作用：任务身份已失效（切账号、撤白名单、超期）时不得再写，
            // 否则旧任务会改掉新身份下的面板和回复策略。预览模式本身仍然通过，只是要求身份有效。
            if (!task.host.readAllowed(task.talker)) {
                InboxStore.markFailed(task.inboxId, task.talker, "任务身份失效 · 已放弃",
                        "生成期间账号、白名单或有效期发生变化", task.usedModel, task.usedSrc,
                        genDurMs, task.usedResult);
                task.host.status("任务身份已失效 · 未记录");
                return;
            }
            task.host.markReply(task.talker, task.sender);
            task.host.prefs().edit().putString("wechat_preview", task.answer)
                    .putString("wechat_preview_session", task.talker).apply();

            SharedPreferences p /* 实际发送时的最新配置 */ = task.host.prefs();
            if (!task.host.sendAllowed(task.talker)) {
                InboxStore.markReply(task.inboxId, task.talker, task.answer, InboxStore.STATE_PREVIEW,
                        "仅预览未发送（未开自动发送）", task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("回复预览已生成 · 未发送");
                return;
            }
            if (SystemClock.elapsedRealtime() - task.at > 80_000L) {
                InboxStore.markFailed(task.inboxId, task.talker, "生成超时未发送",
                        "从收到消息到生成完成已超过 80 秒（" + genDurMs + "ms），为免错乱已放弃发送",
                        task.usedModel, task.usedSrc, genDurMs, task.usedResult);
                task.host.status("消息已过期 · 未发送");
                return;
            }
            InboxStore.markReply(task.inboxId, task.talker, task.answer, InboxStore.STATE_QUEUED,
                    "等待微信确认", task.usedModel, task.usedSrc, genDurMs, task.usedResult);
            boolean sentAsVoice /* 正文是否选择语音提交 */ = false;
            if (task.isVoiceTurn && p.getBoolean("wechat_tts_reply", true)) {
                String ttsEp /* 语音合成接口 */ = p.getString("tts_endpoint", "").trim();
                String ttsMd /* 语音合成模型 */ = p.getString("tts_model", "").trim();
                String ttsVc /* 语音合成音色 */ = p.getString("tts_voice", "alloy").trim();
                try {
                    if (EmotionEngine.enabled(p) && p.getBoolean("wechat_tts_emotion_on", true)) {
                        EmotionEngine.render(p, task.talker); // 预热/更新衰减
                        String _dom /* 当前主情绪 */ = EmotionEngine.dominant(task.talker);
                        String _dv /* 主情绪匹配音色 */ = EmotionEngine.voiceFor(_dom);
                        if (_dv != null && !_dv.isEmpty()) {
                            Log.i(TAG, "tts_emotion_voice " + _dom + " -> " + _dv + " (was " + ttsVc + ")");
                            ttsVc = _dv;
                        }
                    }
                } catch (Throwable ignored) {}
                if (!ttsEp.isEmpty() && !ttsMd.isEmpty()) {
                    try {
                        String vKey /* 语音接口密钥引用 */ = task.vault.voiceKeyOrPrimary();
                        ModelSpeech.SpeechAudio audio /* 语音合成结果 */ = ModelSpeech.synthesizeSpeech(ttsEp, vKey, ttsMd, ttsVc, task.answer);
                        int durMs /* 合成音频时长 */ = Math.max(1000, (int) (audio.pcm.length * 1000L / (audio.sampleRate * 2L)));
                        String pcmB64 /* 编码后的音频载荷 */ = android.util.Base64.encodeToString(audio.pcm, android.util.Base64.NO_WRAP);
                        // 语音通道在 Hook 侧不回 sent ack，不能登记进回执账本（会永远悬挂、永远不落库）。
                        // 这里只把桥写出成功当「已提交」，真实送达状态保持 QUEUED。
                        sentAsVoice = task.host.sendVoice(task.id, task.talker, pcmB64, audio.sampleRate, durMs);
                        if (!sentAsVoice) { task.stream.failed = true; return; }
                        Log.i(TAG, "tts_submitted ms=" + durMs);
                    } catch (Exception ttsErr /* 语音合成异常 */) {
                        Log.w(TAG, "tts_fail " + ttsErr.getClass().getSimpleName() + " · 退回文字回复");
                    }
                }
            }
            if (!sentAsVoice) {
                // 打字延迟放在这里（前台服务）：hook 在后台一 sleep 就被系统冻结，投递会晚好几秒
                int dlo /* 最小打字延迟 */ = Math.max(0, p.getInt("wechat_reply_delay_min", 0));
                int dhi /* 最大打字延迟 */ = Math.max(dlo, p.getInt("wechat_reply_delay_max", 1));
                if (task.fast) { dlo = 0; dhi = 0; }   // 极速模式忽略打字延迟，占位句已经先发了
                int delayMs /* 本次人工打字延迟 */ = dhi <= 0 ? 0
                        : (dlo + (dhi > dlo ? java.util.concurrent.ThreadLocalRandom.current().nextInt(dhi - dlo + 1) : 0)) * 1000;
                if (delayMs > 0) {
                    try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                // 群里被谁 @ 就反 @ 谁：只认真实 wxid 且不能等于群 ID，防止昵称冒充或 @ 错人
                boolean senderIsWxid /* 来源是否为实际成员标识 */ = task.sender != null && !task.sender.equals(task.talker)
                        && task.sender.matches("wxid_[A-Za-z0-9_-]{3,60}");
                // 正文单条提交：Hook的say通道不提供ack，不能据此记录完整回答成功。
                String head /* 经过完整过滤的正式正文 */ = task.answer;
                boolean replyAt /* 是否选用原生群点名通道 */ = task.talker.endsWith("@chatroom")
                        && p.getBoolean("wechat_reply_at", true)
                        && senderIsWxid
                        && !task.noAt
                        && !head.startsWith("@");
                task.engine.acknowledgements.begin(task.id, task.talker, task.inboxId);
                task.engine.acknowledgements.register(task.id, task.id);
                boolean accepted /* 底层是否接受当前提交 */;
                if (replyAt) {
                    accepted = task.host.sendAtSync(task.id, task.talker, task.sender, head);
                    if (accepted) task.engine.recordSentAck(task.id, true);
                } else {
                    accepted = task.host.sendReply(task.id, head);
                }
                if (!accepted) { task.stream.failed = true; return; }
            } else {
                // 语音已交桥提交，但 Hook 不回 ack：只记「已提交」，不写「发送 ->」冒充已送达。
                ChatLog.info("提交 -> 语音 (" + ChatLog.shortName(task.talker) + ") 等待微信处理");
            }

            // 插件事件 reply.after：整段（含分条）发送完成后只推一次，用最终发出的正文。
            // 分条循环里不要重复推；开关默认关时 pushEvent 内部直接 return。
            try {
                org.json.JSONObject ev /* 插件事件载荷 */ = new org.json.JSONObject();
                ev.put("talker", task.talker);
                ev.put("text", task.answer);
                RemoteTools.pushEvent(task.host.prefs(), RemoteTools.EV_REPLY_AFTER, ev);
                // 群聊：自己刚发过言，也开启 10 秒接话窗口（用户要求：发言后续聊自动接）
                if (task.talker != null && task.talker.endsWith("@chatroom")) {
                    GroupWindows.noteAddressedStatic(task.talker, task.sender);
                }
            } catch (Throwable ignored) {
            }

            // 掷中了但模型没挑表情 → 系统兜底发一张（可在设置里关）
            if (task.emojiHit && !task.emojiSentByModel.get() && !sentAsVoice
                    && p.getBoolean("wechat_emoji_send_fallback", true)) {
                String pick /* 语义匹配的自动表情候选 */ = EmojiSendPolicy.pick(task.emojiPoolRef, EMOJI_ROLL);
                if (pick != null) {
                    boolean ok /* 当前操作提交结果 */ = task.media.sendEmojiWithLocal("emoji_auto_" + task.id + "_" + System.currentTimeMillis(),
                            task.talker, pick);
                    Log.i(TAG, "emoji_fallback md5=" + pick + " ok=" + ok);
                    if (!ok) pick = null;
                }
                if (task.emojiDebug) {
                    Log.i(TAG, EmojiSendPolicy.describe(true, task.emojiChance, true,
                            task.emojiPoolRef.size(), false, pick != null));
                }
            } else if (task.emojiDebug) {
                Log.i(TAG, EmojiSendPolicy.describe(true, task.emojiChance, task.emojiHit,
                        task.emojiPoolRef.size(), task.emojiSentByModel.get(), false));
            }
            task.completed = !task.stream.failed && !task.host.denied();
            task.host.status("已请求微信提交 · 送达待确认");
            task.host.onReplyFinished();
    }

}
