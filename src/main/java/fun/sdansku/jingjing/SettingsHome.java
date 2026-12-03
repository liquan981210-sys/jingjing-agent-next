package fun.sdansku.jingjing;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * 设置页主页：顶栏、状态行、行式菜单与各分区摘要。
 *
 * 从 {@link SettingsActivity} 拆出来是因为主页只做「列出入口 + 显示一句摘要」，
 * 点进去的子页面由 {@link SettingsSections} 等类负责；把导航与内容分开后，
 * 活动本身只保留生命周期与跳转。
 */
final class SettingsHome {
    /** 宿主活动，用于访问共享状态与创建视图。 */
    private final SettingsActivity activity;

    /** 绑定宿主活动。 */
    SettingsHome(SettingsActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    /**
     * 主页：Eta 风格行式菜单。每次进入 / 返回都整块重建，绝不渲染输入框和按钮表单。
     */
    void showHome() {
        activity.homePanel.removeAllViews();
        activity.subPanel.removeAllViews();
        activity.subPanel.setVisibility(View.GONE);
        activity.homePanel.setVisibility(View.VISIBLE);

        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(activity.ui.dp(20), activity.ui.dp(12), activity.ui.dp(20), activity.ui.dp(24));
        activity.homePanel.addView(page, new FrameLayout.LayoutParams(-1, -2));
        activity.homePanel.scrollTo(0, 0);
        page.setFocusableInTouchMode(true);
        page.requestFocus();

        addTopBar(page, "模型与密钥安全配置", v -> activity.finish());
        addStatus(page, "密钥仅在原生 Keystore AES-GCM 加密保存，不进入前端页面");

        activity.ui.addSection(page, "模型接入");
        LinearLayout modelCard = menuCard(page);
        menuRow(modelCard, "模", "主模型", mainModelSummary(), "main_model", true);
        menuRow(modelCard, "备", "备用模型", backupSummary(), "backup", false);

        activity.ui.addSection(page, "生成与语音");
        LinearLayout mediaCard = menuCard(page);
        menuRow(mediaCard, "图", "文生图", imageGenSummary(), "image_gen", true);
        menuRow(mediaCard, "音", "语音转写 / 合成", voiceSummary(), "voice", false);

        activity.ui.addSection(page, "对话与人设");
        LinearLayout talkCard = menuCard(page);
        menuRow(talkCard, "人", "人格库", personaSummary(), "persona", true);

        activity.ui.addSection(page, "自动回复");
        LinearLayout replyCard = menuCard(page);
        menuRowSwitch(replyCard, "私", "私聊自动回复", "私聊里自动回消息；关掉则私聊不回（总闸在微信发 /开关 on/off）", "wechat_reply_private", true, true);
        menuRowSwitch(replyCard, "群", "群聊自动回复", "群聊里自动回消息；关掉则群里不回", "wechat_reply_group", true, true);

        activity.ui.addSection(page, "群聊细节");
        LinearLayout groupCard = menuCard(page);
        menuRowSwitch(groupCard, "接", "群聊主动接话", "不用 @ 也能在群里接话（热聊 / 艾特后 10 秒）", "wechat_group_auto_on", true, true);
        menuRowSwitch(groupCard, "隔", "对话隔离", "只接同一个人的后续，避免乱接话", "wechat_group_isolation", true, false);
        menuRow(groupCard, "率", "发言概率", talkSummary(), "talk_value", true);
        menuRow(groupCard, "占", "占位语", placeholderSummary(), "placeholder", true);

        activity.ui.addSection(page, "连接");
        LinearLayout connCard = menuCard(page);
        menuRow(connCard, "握", "同步握手", handshakeSummary(), "sync_handshake", false);

        activity.ui.addSection(page, "扩展");
        LinearLayout extCard = menuCard(page);
        menuRow(extCard, "插", "插件配置", "工具箱插件与参数", "plugins", false);

        activity.ui.addSection(page, "关于");
        LinearLayout aboutCard = menuCard(page);
        menuRow(aboutCard, "版", "版本更新", "当前版本 " + activity.appVersionLabel(), "update", false);

        TextView footer = new TextView(activity);
        footer.setText("鲸鲸 " + activity.appVersionLabel().toUpperCase(Locale.ROOT) + " · 原生密钥保险库");
        footer.setTextSize(10);
        footer.setLetterSpacing(0.08f);
        footer.setTextColor(SettingsActivity.MUTED);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, activity.ui.dp(10), 0, activity.ui.dp(4));
        page.addView(footer);
    }

    /** 占位语副标题：显示开关与主要参数，首页一眼可见 */
    String placeholderSummary() {
        android.content.SharedPreferences sp = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        if (!sp.getBoolean("wechat_placeholder_on", true)) return "已关闭";
        int delay = sp.getInt("wechat_placeholder_delay_ms", 6000); // 触发门槛（毫秒）
        int cool = sp.getInt("wechat_placeholder_cooldown_sec", 600); // 同会话冷却（秒）
        int chance = sp.getInt("wechat_placeholder_chance", 40); // 触发概率（%）
        return "门槛 " + (delay / 1000) + "s · 冷却 " + (cool / 60) + "分 · 概率 " + chance + "%";
    }

    /** 同步握手副标题：提示一键下发 Token，需 Root */
    String handshakeSummary() {
        java.io.File f = new java.io.File(activity.getFilesDir(), BridgeServer.TOKEN_FILE);
        return f.isFile() ? "一键把 Token 下发到微信侧（需 Root）" : "首次同步会生成 Token 并下发";
    }

    /** 顶栏：返回「‹」+ 小字 kicker + 标题。主页点了 finish，子页点了回主页。 */
    void addTopBar(LinearLayout page, String titleText, View.OnClickListener onBack) {
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, activity.ui.dp(2), 0, activity.ui.dp(14));
        page.addView(topBar);

        topBar.addView(activity.ui.circleButton("‹", onBack), new LinearLayout.LayoutParams(activity.ui.dp(36), activity.ui.dp(36)));

        LinearLayout titleBox = new LinearLayout(activity);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(activity.ui.dp(12), 0, 0, 0);
        TextView kicker = new TextView(activity);
        kicker.setText("模型与密钥");
        kicker.setTextSize(9);
        kicker.setLetterSpacing(0.14f);
        kicker.setTextColor(SettingsActivity.MUTED);
        TextView title = new TextView(activity);
        title.setText(titleText);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(SettingsActivity.INK);
        titleBox.addView(kicker);
        titleBox.addView(title);
        topBar.addView(titleBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    }

    /** 每页一条 status 提示（成员变量指向当前页的那一条）。 */
    void addStatus(LinearLayout page, String text) {
        activity.status = new TextView(activity);
        activity.status.setText(text);
        activity.status.setTextSize(11);
        activity.status.setTextColor(SettingsActivity.ACCENT);
        activity.status.setPadding(activity.ui.dp(2), 0, 0, activity.ui.dp(14));
        page.addView(activity.status);
    }

    /** 行式菜单卡片：沿用 ui.card() 的圆角底色，但清掉它自带的内边距，行自己带 padding。 */
    LinearLayout menuCard(LinearLayout parent) {
        LinearLayout box = activity.ui.card(parent);
        box.setPadding(0, 0, 0, 0);
        return box;
    }

    /**
     * 一行带开关的菜单：左圆标 + 中标题/副标题 + 右 CheckBox，点击整行也能切换。
     * divider=false 表示这是卡片最后一行。
     */
    void menuRowSwitch(LinearLayout box, String badge, String title, String subtitle,
                               final String prefKey, boolean def, boolean divider) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.ui.dp(16), activity.ui.dp(14), activity.ui.dp(16), activity.ui.dp(14));

        TextView mark = new TextView(activity);
        mark.setText(badge);
        mark.setTextSize(12);
        mark.setTextColor(SettingsActivity.ACCENT);
        mark.setGravity(Gravity.CENTER);
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.OVAL);
        pill.setColor(SettingsActivity.SOFT_PILL);
        mark.setBackground(pill);
        row.addView(mark, new LinearLayout.LayoutParams(activity.ui.dp(30), activity.ui.dp(30)));

        LinearLayout mid = new LinearLayout(activity);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setPadding(activity.ui.dp(12), 0, activity.ui.dp(8), 0);
        TextView name = new TextView(activity);
        name.setText(title);
        name.setTextSize(16);
        name.setTextColor(SettingsActivity.INK);
        TextView sub = new TextView(activity);
        sub.setText(subtitle);
        sub.setTextSize(12);
        sub.setTextColor(SettingsActivity.MUTED);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = activity.ui.dp(3);
        mid.addView(name);
        mid.addView(sub, subLp);
        row.addView(mid, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final android.widget.CheckBox cb = new android.widget.CheckBox(activity);
        cb.setChecked(activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).getBoolean(prefKey, def));
        cb.setOnCheckedChangeListener((b, checked) ->
                activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit().putBoolean(prefKey, checked).apply());
        row.addView(cb);
        row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));

        box.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (divider) {
            View line = new View(activity);
            line.setBackgroundColor(SettingsActivity.CARD_BORDER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, activity.ui.dp(1)));
            lp.leftMargin = activity.ui.dp(58);
            box.addView(line, lp);
        }
    }

    /**
     * 一行菜单：左圆标图标 + 中标题/副标题 + 右 chevron，行间一条 1px hairline。
     * divider=false 表示这是卡片里最后一行。
     */
    void menuRow(LinearLayout box, String badge, String title, String subtitle,
                         final String sectionKey, boolean divider) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.ui.dp(16), activity.ui.dp(14), activity.ui.dp(16), activity.ui.dp(14));

        TextView mark = new TextView(activity);
        mark.setText(badge);
        mark.setTextSize(12);
        mark.setTextColor(SettingsActivity.ACCENT);
        mark.setGravity(Gravity.CENTER);
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.OVAL);
        pill.setColor(SettingsActivity.SOFT_PILL);
        mark.setBackground(pill);
        row.addView(mark, new LinearLayout.LayoutParams(activity.ui.dp(30), activity.ui.dp(30)));

        LinearLayout mid = new LinearLayout(activity);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setPadding(activity.ui.dp(12), 0, activity.ui.dp(8), 0);
        TextView name = new TextView(activity);
        name.setText(title);
        name.setTextSize(16);
        name.setTextColor(SettingsActivity.INK);
        TextView sub = new TextView(activity);
        sub.setText(subtitle);
        sub.setTextSize(12);
        sub.setTextColor(SettingsActivity.MUTED);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = activity.ui.dp(3);
        mid.addView(name);
        mid.addView(sub, subLp);
        row.addView(mid, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView chevron = new TextView(activity);
        chevron.setText("›");
        chevron.setTextSize(18);
        chevron.setTextColor(SettingsActivity.MUTED);
        chevron.setGravity(Gravity.CENTER);
        row.addView(chevron);

        row.setOnClickListener(v -> activity.showSection(sectionKey));
        box.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (divider) {
            View line = new View(activity);
            line.setBackgroundColor(SettingsActivity.CARD_BORDER);
            box.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, activity.ui.dp(1))));
        }
    }

    /** 主模型副标题：vault 里已存的模型名，没有就是「未配置」。 */
    String mainModelSummary() {
        String m;
        try { m = activity.vault.snapshot().model; }
        catch (RuntimeException e) { m = null; }
        m = m == null ? "" : m.trim();
        return m.isEmpty() ? "未配置" : m;
    }

    /** 备用模型副标题：地址和模型名都填了才算启用。 */
    String backupSummary() {
        String ep = activity.pref("backup_endpoint", "");
        String md = activity.pref("backup_model", "");
        ep = ep == null ? "" : ep.trim();
        md = md == null ? "" : md.trim();
        if (ep.isEmpty() || md.isEmpty()) return "未启用";
        return md;
    }

    /** 文生图副标题。 */
    String imageGenSummary() {
        String ep = activity.pref("image_gen_endpoint", "");
        String md = activity.pref("image_gen_model", "");
        ep = ep == null ? "" : ep.trim();
        md = md == null ? "" : md.trim();
        if (ep.isEmpty() || md.isEmpty()) return "未启用";
        return md;
    }

    /** 语音副标题：STT / TTS 已配的模型名。 */
    String voiceSummary() {
        String stt = activity.pref("stt_model", "");
        String tts = activity.pref("tts_model", "");
        stt = stt == null ? "" : stt.trim();
        tts = tts == null ? "" : tts.trim();
        if (stt.isEmpty() && tts.isEmpty()) return "未配置";
        if (tts.isEmpty()) return "STT · " + stt;
        if (stt.isEmpty()) return "TTS · " + tts;
        return stt + " / " + tts;
    }

    /** 人格库副标题：库里几套 + 当前生效的那套。 */
    String personaSummary() {
        List<PersonaStore.Item> items = PersonaStore.list(activity);
        String active = PersonaStore.matchNameOf(activity, PersonaStore.currentText(activity));
        if (active == null) active = "";
        if (items.isEmpty()) return active.isEmpty() ? "还没有保存过人格" : active;
        return items.size() + "/" + PersonaStore.MAX_PRESETS + " · 当前使用："
                + (active.isEmpty() ? "未标记" : active);
    }

    /** 发言概率副标题：新 p 值优先，否则显示旧的回复概率。 */
    String talkSummary() {
        String tv = activity.pref("wechat_talk_value", "");
        tv = tv == null ? "" : tv.trim();
        if (!tv.isEmpty()) return "整体概率 p = " + tv;
        int chance = -1;
        try {
            chance = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).getInt("wechat_reply_chance", -1);
        } catch (RuntimeException ignored) {}
        return chance < 0 ? "未设置（沿用旧行为）" : "旧回复概率 " + chance + "%";
    }

}
