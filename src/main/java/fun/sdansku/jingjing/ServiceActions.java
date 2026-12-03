package fun.sdansku.jingjing;

import android.content.Intent;
import android.util.Log;

/**
 * 服务收到的动作分发：配置推送、令牌重载、联系人拉取、表情维护、点按发送和两个诊断探针。
 *
 * 从 {@link WechatService} 拆出来的原因：这些分支只做「按 action 调一次某个组件」，
 * 与服务的生命周期、桥接监听、回复引擎都无关，留在主类里会让它继续膨胀。
 */
final class ServiceActions {
    /** 日志标签沿用服务日志。 */
    private static final String TAG = BridgeServer.TAG;
    /** 所属服务，动作里的上下文与组件都从它取。 */
    private final WechatService service;

    /** 绑定所属服务。 */
    ServiceActions(WechatService service /* 所属服务 */) {
        this.service = service;
    }

    /** 按 action 分发；未识别的动作直接忽略。 */
    void dispatch(Intent intent /* 启动参数 */) {
        String action /* 本次动作 */ = intent == null ? null : intent.getAction();
        if (action == null) return;
        if (WechatService.ACTION_TEST_MEDIA.equals(action)) {
            testMedia();
        } else if (WechatService.ACTION_PROBE_SILICON.equals(action)) {
            probeSilicon();
        } else if (WechatService.ACTION_RELOAD_TOKEN.equals(action)) {
            service.bridge.reloadToken();
            service.notify.refresh();
        } else if (WechatService.ACTION_PUSH_CFG.equals(action)) {
            service.pushCurrentCfg();
        } else if (WechatService.ACTION_FETCH_CONTACTS.equals(action)) {
            if (!service.bridge.isAuthedConnected() || !service.bridge.requestContacts()) {
                service.notifyContactsReady(false, 0, "微信尚未连接，请先打开或切回微信");
            }
        } else if (WechatService.ACTION_EMOJI_SELFTEST.equals(action)) {
            emojiSelfTest();
        } else if (WechatService.ACTION_EMOJI_TAG_START.equals(action)) {
            service.emojiTagging.start(intent.getBooleanExtra("retryFailed", false));
        } else if (WechatService.ACTION_EMOJI_TAG_PAUSE.equals(action)) {
            service.emojiTagging.pause();
        } else if (WechatService.ACTION_EMOJI_TAG_RESUME.equals(action)) {
            service.emojiTagging.resume();
        } else if (WechatService.ACTION_EMOJI_TAG_CANCEL.equals(action)) {
            service.emojiTagging.stop();
        } else if (WechatService.ACTION_EMOJI_TAG_ONE.equals(action)) {
            final String md5 /* 单张素材标识 */ = intent.getStringExtra("md5");
            service.emojiExec.execute(() -> {
                boolean ok /* 打标是否成功 */ = service.emojiTagging.tagOne(md5 == null ? "" : md5);
                service.status(ok ? "已为单张表情打标" : "单张打标失败 · 检查模型与图片");
                service.emoji.notifyChanged();
            });
        } else if (WechatService.ACTION_EMOJI_PROBE.equals(action)) {
            if (!service.bridge.isAuthedConnected() || !service.bridge.requestEmojiProbe("manual")) {
                service.status("微信尚未连接 · 无法探测表情库");
            } else {
                service.status("已请求表情库探测");
            }
        } else if (WechatService.ACTION_FETCH_EMOJI.equals(action)) {
            if (!service.bridge.isAuthedConnected() || !service.bridge.requestEmojiList()) {
                service.notifyContactsReady(false, 0, "微信尚未连接");
            }
        } else if (WechatService.ACTION_SEND_PAT.equals(action)) {
            UiSendActions.sendPat(service, intent.getStringExtra("talker"), intent.getStringExtra("user"));
        } else if (WechatService.ACTION_SEND_EMOJI.equals(action)) {
            UiSendActions.sendEmoji(service, service, intent.getStringExtra("talker"),
                    intent.getStringExtra("md5"));
        } else if (WechatService.ACTION_AT_PROBE.equals(action)) {
            service.bridge.requestAtProbe();
        } else if (WechatService.ACTION_SEND_MEDIA.equals(action)) {
            UiSendActions.sendMedia(service, service, intent.getStringExtra("talker"),
                    intent.getStringExtra("media_id"));
        }
    }

    /** 诊断：生图与语音合成各打一次，结果只进日志。 */
    private void testMedia() {
        final ConfigVault vault /* 密钥保险库 */ = new ConfigVault(service);
        final android.content.SharedPreferences prefs /* 当前配置快照 */ = service.prefs();
        new Thread(() -> {
            String imageEndpoint /* 生图接口 */ = prefs.getString("image_gen_endpoint", "").trim();
            String imageModel /* 生图模型 */ = prefs.getString("image_gen_model", "").trim();
            String ttsEndpoint /* 语音接口 */ = prefs.getString("tts_endpoint", "").trim();
            String ttsModel /* 语音模型 */ = prefs.getString("tts_model", "").trim();
            try {
                String b64 = ModelImage.generateImage(imageEndpoint, vault.voiceKeyOrPrimary(),
                        imageModel, "一只可爱的橘猫，卡通风格");
                Log.i(TAG, "MEDIA_TEST image OK b64len=" + b64.length());
            } catch (Exception e) {
                Log.w(TAG, "MEDIA_TEST image FAIL " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
            try {
                ModelSpeech.SpeechAudio audio = ModelSpeech.synthesizeSpeechNoVoice(
                        ttsEndpoint, vault.voiceKeyOrPrimary(), ttsModel, "你好，这是语音测试", "");
                Log.i(TAG, "MEDIA_TEST tts NOVOICE OK pcm=" + audio.pcm.length + " sr=" + audio.sampleRate);
            } catch (Exception e) {
                Log.i(TAG, "MEDIA_TEST tts NOVOICE FAIL " + e.getMessage());
            }
            // 逐个试常见音色，第一个成功就停，避免刷屏
            String[] voices = {"1", "2", "3", "4", "5", "0", "中文女声", "zh-CN-female",
                    "Chinese Female", "CosyVoice2-0.5B"};
            for (String voice : voices) {
                try {
                    ModelSpeech.SpeechAudio audio = ModelSpeech.synthesizeSpeech(
                            ttsEndpoint, vault.voiceKeyOrPrimary(), ttsModel, voice, "你好，这是语音测试");
                    Log.i(TAG, "MEDIA_TEST tts OK voice=" + voice + " pcm=" + audio.pcm.length
                            + " sr=" + audio.sampleRate);
                    break;
                } catch (Exception e) {
                    Log.i(TAG, "MEDIA_TEST tts voice=" + voice + " FAIL " + e.getMessage());
                }
            }
        }, "media-test").start();
    }

    /** 诊断：探测生图/语音密钥可用性，把可用模型名写到本地文件。 */
    private void probeSilicon() {
        final ConfigVault vault /* 密钥保险库 */ = new ConfigVault(service);
        new Thread(() -> {
            String url /* 模型清单地址 */ = "https://api.siliconflow.cn/v1/models";
            String primary /* 主密钥 */ = vault.apiKey();
            String voice /* 语音密钥 */ = vault.voiceKeyOrPrimary();
            Log.i(TAG, "SILICON primary=" + ModelProbe.probeSiliconKey(url, primary));
            if (primary.equals(voice)) {
                Log.i(TAG, "SILICON voice=(同主key)");
                return;
            }
            String response /* 接口原始响应 */ = ModelProbe.probeModels(url, voice);
            try {
                String body /* 去掉响应头后的 JSON */ = response.substring(response.indexOf("{"));
                org.json.JSONArray data /* 模型数组 */ =
                        new org.json.JSONObject(body).optJSONArray("data");
                StringBuilder all /* 逐行模型名 */ = new StringBuilder();
                for (int i = 0; data != null && i < data.length(); i++) {
                    all.append(data.getJSONObject(i).optString("id", "")).append('\n');
                }
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(service.getFilesDir(), "silicon_models.txt"), false);
                try {
                    out.write(all.toString().getBytes("UTF-8"));
                    out.flush();
                } finally {
                    out.close();
                }
                Log.i(TAG, "SILICON voice=HTTP200 模型已写文件 count=" + (data == null ? 0 : data.length()));
            } catch (Exception e) {
                Log.i(TAG, "SILICON voice raw(前200)=" + response.substring(0, Math.min(200, response.length())));
            }
        }, "silicon-probe").start();
    }

    /** 诊断：按第一页拉一次表情清单并存盘，供排查结构与字段变化。 */
    private void emojiSelfTest() {
        service.emojiExec.execute(() -> {
            try {
                org.json.JSONObject request /**/ = new org.json.JSONObject();
                request.put("op", "page");
                request.put("filter", "all");
                request.put("offset", 0);
                request.put("limit", 5);
                org.json.JSONObject data = EmojiOps.handle(service, request);
                java.io.FileOutputStream out = new java.io.FileOutputStream(
                        new java.io.File(service.getFilesDir(), "emoji_page.json"), false);
                try {
                    out.write((data == null ? "{}" : data.toString()).getBytes("UTF-8"));
                    out.flush();
                } finally {
                    try { out.close(); } catch (Exception ignored) {}
                }
                Log.i(TAG, "emoji_selftest ok items=" + (data == null ? -1
                        : data.optJSONArray("items") == null ? -1
                        : data.optJSONArray("items").length()));
            } catch (Throwable t) {
                Log.w(TAG, "emoji_selftest fail " + t.getClass().getSimpleName());
            }
        });
    }
}