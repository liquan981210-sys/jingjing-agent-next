package fun.sdansku.jingjing;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * 设置页各子页面的组装：模型、备份、生图、语音、人格、接话概率、插件、更新。
 *
 * 从 {@link SettingsActivity} 拆出来是因为每个子页面都是「一排卡片 + 若干控件 + 事件绑定」，
 * 逻辑上并列、互不依赖；留在活动里会把导航与生命周期代码淹掉。
 */
final class SettingsSections {
    /** 宿主活动，用于访问共享状态与创建视图。 */
    private final SettingsActivity activity;

    /** 绑定宿主活动。 */
    SettingsSections(SettingsActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    /** 主模型：结构 / 模型名 / 密钥 / 保存主模型 */
    void sectionMainModel(LinearLayout page) {
        // Primary activity.model section (Linux 运行时与分条/防抖设置已全部迁回 WebUI)
        activity.ui.addKicker(page, "主模型");
        LinearLayout mainBox = activity.ui.card(page);
        activity.endpoint = activity.ui.flatField(mainBox, "HTTPS 接口完整地址（到 /chat/completions）", activity.pref("endpoint", ""), 4096, true);
        LinearLayout toolsRow = activity.ui.buttonRow(mainBox);
        activity.probeButton = activity.ui.outlineButton("测试延迟", v -> activity.probeEndpoint());
        activity.ui.addRowButton(toolsRow, activity.probeButton, 1f, activity.ui.dp(8));
        activity.models = activity.ui.outlineButton("获取模型列表", v -> activity.fetchModels());
        activity.ui.addRowButton(toolsRow, activity.models, 1f, 0);

        activity.model = activity.ui.flatField(mainBox, "模型名称", activity.pref("model", ""), 256, true);
        activity.key = activity.ui.flatField(mainBox, "API 密钥（留空沿用已存密钥）", "", 4096, true);
        activity.key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        activity.key.setSaveEnabled(false);
        LinearLayout saveMain = activity.ui.buttonRow(mainBox);
        activity.ui.addRowButton(saveMain, activity.ui.primaryButton("保存主模型", v -> {
            try {
                activity.vault.put(activity.endpoint.getText().toString(), activity.key.getText().toString(),
                        activity.model.getText().toString(), PersonaStore.currentText(activity));
                activity.key.setText("");
                activity.status.setText("主模型已加密保存");
            } catch (RuntimeException e) {
                activity.status.setText("保存失败 · 请检查接口地址、模型名和密钥");
            }
        }), 1f, 0);
    }

    /** 备用模型（可折叠） */
    void sectionBackup(LinearLayout page) {
        // Backup activity.model section (collapsible)
        activity.ui.addKicker(page, "备用模型");
        LinearLayout bkBox = activity.ui.card(page);
        String curBkEp = activity.pref("backup_endpoint", "");
        String curBkMd = activity.pref("backup_model", "");
        boolean hasBackup = !curBkEp.trim().isEmpty() && !curBkMd.trim().isEmpty();

        LinearLayout bkHead = new LinearLayout(activity);
        bkHead.setOrientation(LinearLayout.HORIZONTAL);
        bkHead.setGravity(Gravity.CENTER_VERTICAL);
        bkBox.addView(bkHead);

        TextView bkLabel = new TextView(activity);
        bkLabel.setText(hasBackup ? ("备用模型 · " + curBkMd) : "备用模型 · 未启用");
        bkLabel.setTextSize(13);
        bkLabel.setTextColor(SettingsActivity.INK);
        bkHead.addView(bkLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout bkBody = new LinearLayout(activity);
        bkBody.setOrientation(LinearLayout.VERTICAL);
        bkBody.setVisibility(hasBackup ? View.VISIBLE : View.GONE);

        final Button bkToggle = activity.ui.outlineButton(hasBackup ? "收起" : "配置备用", null);
        bkToggle.setPadding(activity.ui.dp(12), activity.ui.dp(5), activity.ui.dp(12), activity.ui.dp(5));
        bkToggle.setOnClickListener(v -> {
            boolean show = bkBody.getVisibility() != View.VISIBLE;
            bkBody.setVisibility(show ? View.VISIBLE : View.GONE);
            bkToggle.setText(show ? "收起" : "配置备用");
        });
        bkHead.addView(bkToggle);
        bkBox.addView(bkBody);

        EditText backupEndpoint = activity.ui.flatField(bkBody, "备用 HTTPS 接口地址（留空清除备用）", curBkEp, 4096, true);
        EditText backupModel = activity.ui.flatField(bkBody, "备用模型名称", curBkMd, 256, true);
        EditText backupKey = activity.ui.flatField(bkBody, "备用密钥（留空沿用已存密钥）", "", 4096, true);
        backupKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        backupKey.setSaveEnabled(false);

        LinearLayout bkTools = activity.ui.buttonRow(bkBody);
        final Button bkModels = activity.ui.outlineButton("获取模型列表", null);
        activity.ui.addRowButton(bkTools, bkModels, 1f, 0);
        bkModels.setOnClickListener(v -> activity.pickModel(bkModels, backupEndpoint, backupKey,
                backupModel, "备用模型", () -> activity.vault.backupSnapshot().apiKey));

        LinearLayout bkSaveRow = activity.ui.buttonRow(bkBody);
        activity.ui.addRowButton(bkSaveRow, activity.ui.primaryButton("保存备用模型", v -> {
            try {
                String ep = backupEndpoint.getText().toString().trim();
                String md = backupModel.getText().toString().trim();
                activity.vault.putBackup(ep, backupKey.getText().toString(), md);
                backupKey.setText("");
                boolean active = !ep.isEmpty() && !md.isEmpty();
                bkLabel.setText(active ? ("备用模型 · " + md) : "备用模型 · 未启用");
                activity.status.setText(active ? "备用模型已保存" : "备用模型已清除");
            } catch (RuntimeException e) {
                activity.status.setText("备用模型保存失败 · 请填好地址、模型和密钥");
            }
        }), 1f, 0);
    }

    /** 文生图（可折叠，沿用主密钥） */
    void sectionImageGen(LinearLayout page) {
        // Optional Image Generation activity.endpoint (/images/generations, reuses primary API activity.key)
        activity.ui.addKicker(page, "文生图（可选）");
        LinearLayout igBox = activity.ui.card(page);
        String curIgEp = activity.pref("image_gen_endpoint", "");
        String curIgMd = activity.pref("image_gen_model", "");
        boolean hasIg = !curIgEp.trim().isEmpty() && !curIgMd.trim().isEmpty();

        LinearLayout igHead = new LinearLayout(activity);
        igHead.setOrientation(LinearLayout.HORIZONTAL);
        igHead.setGravity(Gravity.CENTER_VERTICAL);
        igBox.addView(igHead);

        TextView igLabel = new TextView(activity);
        igLabel.setText(hasIg ? ("文生图 · " + curIgMd) : "文生图接口 · 未启用");
        igLabel.setTextSize(13);
        igLabel.setTextColor(SettingsActivity.INK);
        igHead.addView(igLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout igBody = new LinearLayout(activity);
        igBody.setOrientation(LinearLayout.VERTICAL);
        igBody.setVisibility(hasIg ? View.VISIBLE : View.GONE);

        final Button igToggle = activity.ui.outlineButton(hasIg ? "收起" : "配置生图", null);
        igToggle.setPadding(activity.ui.dp(12), activity.ui.dp(5), activity.ui.dp(12), activity.ui.dp(5));
        igToggle.setOnClickListener(v -> {
            boolean show = igBody.getVisibility() != View.VISIBLE;
            igBody.setVisibility(show ? View.VISIBLE : View.GONE);
            igToggle.setText(show ? "收起" : "配置生图");
        });
        igHead.addView(igToggle);
        igBox.addView(igBody);

        EditText igEndpoint = activity.ui.flatField(igBody, "HTTPS 生图接口（如 .../v1/images/generations，留空关闭）", curIgEp, 4096, true);
        EditText igModel = activity.ui.flatField(igBody, "生图模型名（如 flux-schnell / dall-e-3）", curIgMd, 256, true);
        LinearLayout igTools = activity.ui.buttonRow(igBody);
        final Button igModels = activity.ui.outlineButton("获取模型列表", null);
        activity.ui.addRowButton(igTools, igModels, 1f, 0);
        igModels.setOnClickListener(v -> activity.pickModel(igModels, igEndpoint, null,
                igModel, "生图模型", () -> activity.vault.apiKey()));
        LinearLayout igSave = activity.ui.buttonRow(igBody);
        activity.ui.addRowButton(igSave, activity.ui.primaryButton("保存生图配置（沿用主密钥）", v -> {
            String ep = igEndpoint.getText().toString().trim();
            String md = igModel.getText().toString().trim();
            activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit()
                    .putString("image_gen_endpoint", ep)
                    .putString("image_gen_model", md).apply();
            boolean on = !ep.isEmpty() && !md.isEmpty();
            igLabel.setText(on ? ("文生图 · " + md) : "文生图接口 · 未启用");
            activity.status.setText(on ? "文生图配置已保存" : "文生图已关闭");
        }), 1f, 0);
    }

    /** 语音转写 / 合成（可折叠） */
    void sectionVoice(LinearLayout page) {
        // Optional Voice (STT / TTS) endpoints
        activity.ui.addKicker(page, "语音转写 / 合成");
        LinearLayout vcBox = activity.ui.card(page);
        String curSttEp = activity.pref("stt_endpoint", "");
        String curSttMd = activity.pref("stt_model", "");
        String curTtsEp = activity.pref("tts_endpoint", "");
        String curTtsMd = activity.pref("tts_model", "");
        String curTtsVc = activity.pref("tts_voice", "alloy");
        boolean hasVc = (!curSttEp.isEmpty() && !curSttMd.isEmpty()) || (!curTtsEp.isEmpty() && !curTtsMd.isEmpty());

        LinearLayout vcHead = new LinearLayout(activity);
        vcHead.setOrientation(LinearLayout.HORIZONTAL);
        vcHead.setGravity(Gravity.CENTER_VERTICAL);
        vcBox.addView(vcHead);

        TextView vcLabel = new TextView(activity);
        vcLabel.setText(hasVc ? "语音转写/合成 · 已配置" : "语音 STT / TTS · 未配置");
        vcLabel.setTextSize(13);
        vcLabel.setTextColor(SettingsActivity.INK);
        vcHead.addView(vcLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout vcBody = new LinearLayout(activity);
        vcBody.setOrientation(LinearLayout.VERTICAL);
        vcBody.setVisibility(hasVc ? View.VISIBLE : View.GONE);

        final Button vcToggle = activity.ui.outlineButton(hasVc ? "收起" : "配置语音", null);
        vcToggle.setPadding(activity.ui.dp(12), activity.ui.dp(5), activity.ui.dp(12), activity.ui.dp(5));
        vcToggle.setOnClickListener(v -> {
            boolean show = vcBody.getVisibility() != View.VISIBLE;
            vcBody.setVisibility(show ? View.VISIBLE : View.GONE);
            vcToggle.setText(show ? "收起" : "配置语音");
        });
        vcHead.addView(vcToggle);
        vcBox.addView(vcBody);

        EditText sttEp = activity.ui.flatField(vcBody, "STT 语音转文字地址（.../v1/audio/transcriptions）", curSttEp, 4096, true);
        EditText sttMd = activity.ui.flatField(vcBody, "STT 模型（如 whisper-1 / FunAudioLLM/SenseVoiceSmall）", curSttMd, 256, true);
        EditText ttsEp = activity.ui.flatField(vcBody, "TTS 文字转语音地址（.../v1/audio/speech）", curTtsEp, 4096, true);
        EditText ttsMd = activity.ui.flatField(vcBody, "TTS 模型（如 tts-1）", curTtsMd, 256, true);
        EditText ttsVc = activity.ui.flatField(vcBody, "TTS 音色（如 alloy / nova）", curTtsVc, 128, true);
        EditText vcKey = activity.ui.flatField(vcBody, "语音专用密钥（留空沿用主模型密钥，填 - 清除）", "", 4096, true);
        vcKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        vcKey.setSaveEnabled(false);
        // 小字说明：语音除非单独填密钥，否则走主/语音密钥
        TextView vcHint = new TextView(activity);
        vcHint.setTextSize(10);
        vcHint.setTextColor(SettingsActivity.MUTED);
        vcHint.setPadding(activity.ui.dp(2), activity.ui.dp(2), 0, 0);
        vcHint.setText("「获取模型列表」用的密钥：先看上面的语音密钥，留空则用主模型密钥");
        vcBody.addView(vcHint);

        LinearLayout sttTools = activity.ui.buttonRow(vcBody);
        final Button sttModels = activity.ui.outlineButton("获取 STT 模型", null);
        final Button ttsModels = activity.ui.outlineButton("获取 TTS 模型", null);
        activity.ui.addRowButton(sttTools, sttModels, 1f, activity.ui.dp(8));
        activity.ui.addRowButton(sttTools, ttsModels, 1f, 0);
        sttModels.setOnClickListener(v -> activity.pickModel(sttModels, sttEp, vcKey,
                sttMd, "STT 模型", () -> activity.vault.voiceKeyOrPrimary()));
        ttsModels.setOnClickListener(v -> activity.pickModel(ttsModels, ttsEp, vcKey,
                ttsMd, "TTS 模型", () -> activity.vault.voiceKeyOrPrimary()));

        LinearLayout vcSave = activity.ui.buttonRow(vcBody);
        activity.ui.addRowButton(vcSave, activity.ui.primaryButton("保存语音接口配置", v -> {
            try {
                activity.vault.putVoice(sttEp.getText().toString(), sttMd.getText().toString(),
                        ttsEp.getText().toString(), ttsMd.getText().toString(),
                        ttsVc.getText().toString(), vcKey.getText().toString());
                vcKey.setText("");
                boolean on = (!sttEp.getText().toString().trim().isEmpty() && !sttMd.getText().toString().trim().isEmpty())
                        || (!ttsEp.getText().toString().trim().isEmpty() && !ttsMd.getText().toString().trim().isEmpty());
                vcLabel.setText(on ? "语音转写/合成 · 已配置" : "语音 STT / TTS · 未配置");
                activity.status.setText("语音 STT / TTS 配置已保存");
            } catch (RuntimeException e) {
                activity.status.setText("语音配置保存失败");
            }
        }), 1f, 0);
    }

    /** 人格库 */
    void sectionPersona(LinearLayout page) {
        // ---- 全局人格：卡片列表，替代原来那个 8192 字大框 ----
        activity.ui.addKicker(page, "人格库");
        LinearLayout personaBox = activity.ui.card(page);

        activity.personaHead = new TextView(activity);
        activity.personaHead.setTextSize(11);
        activity.personaHead.setTextColor(SettingsActivity.MUTED);
        activity.personaHead.setPadding(activity.ui.dp(2), 0, 0, activity.ui.dp(2));
        personaBox.addView(activity.personaHead);

        activity.personaListBox = new LinearLayout(activity);
        activity.personaListBox.setOrientation(LinearLayout.VERTICAL);
        personaBox.addView(activity.personaListBox);

        LinearLayout personaRow = activity.ui.buttonRow(personaBox);
        activity.ui.addRowButton(personaRow, activity.ui.primaryButton("＋ 新建人格", v ->
                activity.persona.showPersonaEditor(null, activity.personaHead)), 0.5f, activity.ui.dp(8));
        activity.ui.addRowButton(personaRow, activity.ui.outlineButton("恢复内置预设", v ->
                new AlertDialog.Builder(activity)
                        .setTitle("恢复内置预设人格")
                        .setMessage("会新建/覆盖一套「" + PersonaStore.DEFAULT_PERSONA_NAME + "」并切过去，其他自定义人格不受影响。")
                        .setPositiveButton("恢复", (d, w) -> {
                            boolean ok = PersonaStore.save(activity, PersonaStore.DEFAULT_PERSONA_NAME, PersonaStore.DEFAULT_PERSONA)
                                    && PersonaStore.apply(activity, PersonaStore.DEFAULT_PERSONA_NAME);
                            activity.status.setText(ok ? "已恢复内置预设" : "恢复失败 · 库满了（20 套）");
                            activity.persona.renderPersonaList(activity.personaHead);
                        })
                        .setNegativeButton("取消", null).show()), 0.5f, 0);

        activity.persona.renderPersonaList(activity.personaHead);
    }

    /** 发言概率 */
    void sectionTalkValue(LinearLayout page) {
        // ---- 发言概率：talk_value + 规则组（写 agent_config，MessagePipeline 热读）----
        activity.ui.addKicker(page, "发言概率");
        LinearLayout talkBox = activity.ui.card(page);
        final EditText talkValueField = activity.ui.flatField(talkBox,
                "整体发言概率 p（0~1，留空＝沿用旧「回复概率」；0.9 表示约九成回）",
                activity.pref("wechat_talk_value", ""), 16, true);
        final EditText talkRulesField = activity.ui.flatField(talkBox,
                "分场景规则（换行或 | 分隔），例：群123@chatroom@0.3 ｜ 私聊wxid@1 ｜ 23-07@0.8",
                activity.pref("wechat_talk_rules", ""), 4000, false);
        final TextView talkHint = new TextView(activity);
        talkHint.setTextSize(11);
        talkHint.setTextColor(SettingsActivity.MUTED);
        talkHint.setPadding(activity.ui.dp(2), activity.ui.dp(4), 0, 0);
        talkHint.setText("留空则与旧版完全一致；一旦填了 p<1，群聊也会按概率跳过。改完重启微信生效。");
        talkBox.addView(talkHint);
        LinearLayout talkSaveRow = activity.ui.buttonRow(talkBox);
        activity.ui.addRowButton(talkSaveRow, activity.ui.primaryButton("保存发言概率", v -> {
            String tv = talkValueField.getText().toString().trim();
            String tr = talkRulesField.getText().toString().trim();
            activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit()
                    .putString("wechat_talk_value", tv)
                    .putString("wechat_talk_rules", tr).apply();
            activity.status.setText(tv.isEmpty() && tr.isEmpty()
                    ? "发言概率已清空（恢复旧行为）" : "发言概率已保存");
        }), 1f, 0);
    }

    /** 占位语：慢请求时先说一句「我看看喵」之类的频率控制 */
    void sectionPlaceholder(LinearLayout page) {
        activity.ui.addKicker(page, "占位语");
        LinearLayout box = activity.ui.card(page);
        final SharedPreferences p = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);

        final Switch onSwitch = new Switch(activity);
        onSwitch.setText("启用占位语（模型慢时先说一句，如「我看看喵」）");
        onSwitch.setChecked(p.getBoolean("wechat_placeholder_on", true));
        box.addView(onSwitch);

        final Switch groupSwitch = new Switch(activity);
        groupSwitch.setText("群聊里没被 @ 也发（默认关，群里保持清净）");
        groupSwitch.setChecked(p.getBoolean("wechat_placeholder_group", false));
        box.addView(groupSwitch);

        final EditText delayField = activity.ui.flatField(box,
                "触发门槛（毫秒）：模型超过这么久没吐字才发，默认 6000",
                String.valueOf(p.getInt("wechat_placeholder_delay_ms", 6000)), 6, true);
        final EditText coolField = activity.ui.flatField(box,
                "同会话冷却（秒）：这段时间内最多一句，默认 600（＝10 分钟）",
                String.valueOf(p.getInt("wechat_placeholder_cooldown_sec", 600)), 6, true);
        final EditText chanceField = activity.ui.flatField(box,
                "触发概率（0~100）：过了门槛还要按概率发，默认 40，越小越少",
                String.valueOf(p.getInt("wechat_placeholder_chance", 40)), 3, true);
        final EditText phrasesField = activity.ui.flatField(box,
                "短语池（一行一句，或用 | 分隔；留空＝默认「我看看喵 / 等一下下～ / 嗯，让我想想 / 等我一下哦」）",
                p.getString("wechat_placeholder_phrases", ""), 4000, false);

        TextView hint = new TextView(activity);
        hint.setTextSize(11);
        hint.setTextColor(SettingsActivity.MUTED);
        hint.setPadding(activity.ui.dp(2), activity.ui.dp(4), 0, 0);
        hint.setText("规则：群聊没被 @ 默认不发；私聊或被 @ → 首字超过门槛 → 再按概率 → 同会话冷却内最多一句。保存后立即生效（对之后的消息）。");
        box.addView(hint);

        LinearLayout saveRow = activity.ui.buttonRow(box);
        activity.ui.addRowButton(saveRow, activity.ui.primaryButton("保存占位语设置", v -> {
            int delay = parseClamp(delayField.getText().toString(), 6000, 500, 60000); // 门槛 0.5~60s
            int cool = parseClamp(coolField.getText().toString(), 600, 10, 86400); // 冷却 10s~24h
            int chance = parseClamp(chanceField.getText().toString(), 40, 0, 100); // 概率 0~100
            activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit()
                    .putBoolean("wechat_placeholder_on", onSwitch.isChecked())
                    .putBoolean("wechat_placeholder_group", groupSwitch.isChecked())
                    .putInt("wechat_placeholder_delay_ms", delay)
                    .putInt("wechat_placeholder_cooldown_sec", cool)
                    .putInt("wechat_placeholder_chance", chance)
                    .putString("wechat_placeholder_phrases", phrasesField.getText().toString().trim())
                    .apply();
            delayField.setText(String.valueOf(delay));
            coolField.setText(String.valueOf(cool));
            chanceField.setText(String.valueOf(chance));
            activity.status.setText("占位语设置已保存 · 立即生效");
        }), 1f, 0);
    }

    /** 解析整数并夹到合法区间；非法输入回落默认值（配置项属于用户输入，必须校验） */
    private int parseClamp(String raw /* 输入文本 */, int def /* 默认值 */, int min /* 下限 */, int max /* 上限 */) {
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 同步握手：把桥 Token 下发到微信侧（需 Root），新装 / 换机后点一次即可握手 */
    void sectionHandshake(LinearLayout page) {
        activity.ui.addKicker(page, "同步握手");
        LinearLayout box = activity.ui.card(page);
        TextView hint = new TextView(activity);
        hint.setTextSize(11);
        hint.setTextColor(SettingsActivity.MUTED);
        hint.setPadding(activity.ui.dp(2), 0, 0, activity.ui.dp(6));
        hint.setText("新安装或换手机后，微信侧还没有握手 Token，桥不会被接受。"
                + "点下面按钮把模块侧的 Token 用 Root 下发到微信侧（权限 0600）。"
                + "微信下一次连上会自动完成握手；若一直连不上，重启一次微信。");
        box.addView(hint);
        final Button syncBtn = activity.ui.outlineButton("立即同步握手 Token", null);
        LinearLayout row = activity.ui.buttonRow(box);
        activity.ui.addRowButton(row, syncBtn, 1f, 0);
        syncBtn.setOnClickListener(v -> {
            syncBtn.setEnabled(false);
            activity.status.setText("正在同步握手 Token…");
            activity.worker.execute(() -> {
                BridgeSync.Result r = BridgeSync.syncToWechat(activity); // 后台执行 su 下发
                if (r.ok) {
                    try {
                        activity.startService(new android.content.Intent(activity, WechatService.class)
                                .setAction(WechatService.ACTION_RELOAD_TOKEN));
                    } catch (RuntimeException ignored) {}
                }
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || activity.isFinishing()) return;
                    syncBtn.setEnabled(true);
                    activity.status.setText(r.message);
                });
            });
        });
    }

    /** 插件配置 */
    void sectionPlugins(LinearLayout page) {
        // ---- 插件配置：清单来自工具箱 /tools，改动写回 config.json 热加载 ----
        activity.ui.addKicker(page, "插件配置");
        LinearLayout pluginBox = activity.ui.card(page);
        TextView pluginHint = new TextView(activity);
        pluginHint.setTextSize(11);
        pluginHint.setTextColor(SettingsActivity.MUTED);
        pluginHint.setPadding(activity.ui.dp(2), 0, 0, activity.ui.dp(6));
        pluginHint.setText("插件来自本地工具箱的 /tools 清单；改完点保存写回 config.json 热加载。"
                + "需先在技能页部署并启动本地 Linux 工具箱。");
        pluginBox.addView(pluginHint);

        final SharedPreferences pluginPrefs = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        activity.pluginEventsButton = activity.ui.outlineButton(activity.plugins.eventsButtonLabel(pluginPrefs), null);
        activity.pluginEventsButton.setOnClickListener(v -> {
            boolean next = !activity.plugins.eventsEnabled(pluginPrefs);
            activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit()
                    .putBoolean(RemoteTools.PREF_EVENTS_ON, next).apply();
            activity.pluginEventsButton.setText(activity.plugins.eventsButtonLabel(pluginPrefs));
            activity.status.setText(next ? "插件事件推送已开启" : "插件事件推送已关闭");
        });
        LinearLayout pluginEventRow = activity.ui.buttonRow(pluginBox);
        activity.ui.addRowButton(pluginEventRow, activity.pluginEventsButton, 1f, 0);

        activity.pluginFieldsBox = new LinearLayout(activity);
        activity.pluginFieldsBox.setOrientation(LinearLayout.VERTICAL);
        pluginBox.addView(activity.pluginFieldsBox);
        activity.plugins.renderPluginFields();

        final Button refreshPlugins = activity.ui.outlineButton("刷新插件", null);
        LinearLayout pluginBtnRow = activity.ui.buttonRow(pluginBox);
        activity.ui.addRowButton(pluginBtnRow, refreshPlugins, 1f, activity.ui.dp(8));
        activity.ui.addRowButton(pluginBtnRow, activity.ui.primaryButton("保存插件配置", v -> activity.plugins.savePluginConfig()), 1f, 0);
        refreshPlugins.setOnClickListener(v -> activity.plugins.loadPlugins(refreshPlugins));
    }

    /** 版本更新 */
    void sectionUpdate(LinearLayout page) {
        // ---- 版本更新：只查 GitHub Releases 的 tag，不下载、不静默安装 ----
        activity.ui.addKicker(page, "版本更新");
        LinearLayout updateBox = activity.ui.card(page);
        final TextView updateStatus = new TextView(activity);
        updateStatus.setTextSize(11);
        updateStatus.setTextColor(SettingsActivity.MUTED);
        updateStatus.setPadding(activity.ui.dp(2), 0, 0, 0);
        updateStatus.setText("当前版本 " + UpdateCheck.currentVersion(activity));
        updateBox.addView(updateStatus);
        final Button checkUpdate = activity.ui.outlineButton("检查更新", null);
        LinearLayout updateRow = activity.ui.buttonRow(updateBox);
        activity.ui.addRowButton(updateRow, checkUpdate, 1f, 0);
        checkUpdate.setOnClickListener(v -> {
            checkUpdate.setEnabled(false);
            updateStatus.setText("检查中…");
            final String current = UpdateCheck.currentVersion(activity);
            activity.worker.execute(() -> {
                final String tag = UpdateCheck.latestTag();
                final String text;
                if (tag == null || tag.isEmpty()) {
                    text = "检查更新失败（网络不可用或接口限流）";
                } else if (UpdateCheck.compareVersion(tag, current) > 0) {
                    text = "发现新版本 " + tag + "（当前 " + current + "）";
                } else {
                    text = "已是最新版本（" + current + "）";
                }
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || activity.isFinishing()) return;
                    checkUpdate.setEnabled(true);
                    updateStatus.setText(text);
                });
            });
        });
    }


}
