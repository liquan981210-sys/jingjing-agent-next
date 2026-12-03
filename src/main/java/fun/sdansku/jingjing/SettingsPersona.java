package fun.sdansku.jingjing;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.text.InputFilter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 设置页的人格管理区：列表、卡片、操作菜单与编辑器。
 *
 * 从 {@link SettingsActivity} 拆出来是因为人格是一套独立的增删改查（经 PersonaStore），
 * 与模型、备份、插件等设置项没有交集；活动本身只负责把入口挂到卡片上。
 */
final class SettingsPersona {
    /** 宿主活动，用于访问共享状态与创建视图。 */
    private final SettingsActivity activity;

    /** 绑定宿主活动。 */
    SettingsPersona(SettingsActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    /** 重绘人格卡片列表。 */
    void renderPersonaList(TextView head) {
        if (activity.personaListBox == null) return;
        activity.personaListBox.removeAllViews();
        List<PersonaStore.Item> items = PersonaStore.list(activity);
        String active = PersonaStore.matchNameOf(activity, PersonaStore.currentText(activity));
        if (head != null) {
            head.setText(items.isEmpty()
                    ? "全局人格 · 还没有保存过（当前运行时用的仍是旧的那段正文）"
                    : "全局人格 " + items.size() + "/" + PersonaStore.MAX_PRESETS
                      + " · 当前使用：" + (active.isEmpty() ? "未标记" : active));
        }
        addImportExportRow(head);
        if (items.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setTextSize(11);
            empty.setTextColor(SettingsActivity.MUTED);
            empty.setPadding(0, activity.ui.dp(8), 0, activity.ui.dp(2));
            empty.setText("点下面「＋ 新建人格」写一套，之后切换不用再粘贴长文");
            activity.personaListBox.addView(empty);
            return;
        }
        for (PersonaStore.Item item : items) {
            activity.personaListBox.addView(personaCardView(item, item.name.equals(active), head));
        }
    }

    /** 人格库顶部：导入/导出 md 卡片的按钮行。 */
    void addImportExportRow(final TextView head) {
        LinearLayout row = activity.ui.buttonRow(activity.personaListBox);
        Button imp = activity.ui.outlineButton("导入 .md（粘贴）", v -> showImportDialog(head));
        Button exp = activity.ui.outlineButton("导出当前 .md", v -> showExportDialog());
        activity.ui.addRowButton(row, imp, 1f, activity.ui.dp(8));
        activity.ui.addRowButton(row, exp, 1f, 0);
    }

    /** 粘贴一段 BG 卡片 .md，解析并保存、切换。 */
    void showImportDialog(final TextView head) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = activity.ui.dp(16);
        form.setPadding(pad, activity.ui.dp(2), pad, 0);
        TextView tip = new TextView(activity);
        tip.setTextSize(11);
        tip.setTextColor(SettingsActivity.MUTED);
        tip.setText("把 BG 角色卡 .md 的内容整段粘贴进来（可含 --- 头部）；解析出 name 与正文后保存并切换。");
        form.addView(tip);
        final EditText in = new EditText(activity);
        in.setGravity(Gravity.TOP | Gravity.START);
        in.setTextSize(12);
        in.setHint("---\nname: 角色名\nsummary: 一句话\n---\n\n正文……");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, activity.ui.dp(240));
        form.addView(in, lp);
        ScrollView sc = new ScrollView(activity);
        sc.addView(form);
        new AlertDialog.Builder(activity)
                .setTitle("导入 .md 人设卡")
                .setView(sc)
                .setPositiveButton("导入", (d, w) -> {
                    String name = PersonaStore.importMarkdown(activity, in.getText().toString());
                    if (name.isEmpty()) {
                        activity.status.setText("导入失败：内容为空或格式不对");
                        return;
                    }
                    PersonaStore.apply(activity, name);
                    activity.status.setText("已导入并切换：" + name);
                    renderPersonaList(head);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 把当前使用的人设导出成 md，弹窗展示并可复制到剪贴板。 */
    void showExportDialog() {
        String active = PersonaStore.matchNameOf(activity, PersonaStore.currentText(activity));
        if (active.isEmpty()) active = PersonaStore.activeName(activity);
        String md = PersonaStore.toMarkdown(activity, active);
        if (md == null) {
            activity.status.setText("当前没有可导出的人设");
            return;
        }
        final String export = md;
        new AlertDialog.Builder(activity)
                .setTitle("导出 .md · " + active)
                .setMessage(md)
                .setPositiveButton("复制到剪贴板", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("persona", export));
                    activity.status.setText("已复制 .md 到剪贴板");
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 一张人格卡片：名字 / 摘要 / 字数+创建时间 / ⋮ 菜单。点卡片直接编辑。 */
    View personaCardView(final PersonaStore.Item item, boolean active, final TextView head) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(activity.ui.dp(14), activity.ui.dp(12), activity.ui.dp(14), activity.ui.dp(12));
        box.setBackground(activity.ui.roundedBox(SettingsActivity.INPUT_BG, SettingsActivity.CARD_BORDER, 14, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = activity.ui.dp(10);
        box.setLayoutParams(lp);

        LinearLayout headRow = new LinearLayout(activity);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(activity);
        name.setText(active ? (item.name + "  · 使用中") : item.name);
        name.setTextSize(14);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(active ? SettingsActivity.ACCENT : SettingsActivity.INK);
        headRow.addView(name, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button more = activity.ui.outlineButton("⋮", v -> showPersonaMenu(item, head));
        more.setPadding(activity.ui.dp(10), activity.ui.dp(2), activity.ui.dp(10), activity.ui.dp(2));
        more.setMinimumWidth(activity.ui.dp(38));
        headRow.addView(more);
        box.addView(headRow);

        TextView summary = new TextView(activity);
        summary.setText(item.summary(60));
        summary.setTextSize(12);
        summary.setTextColor(SettingsActivity.INK);
        summary.setPadding(0, activity.ui.dp(6), 0, 0);
        box.addView(summary);

        TextView meta = new TextView(activity);
        meta.setText(item.length() + " 字 · " + timeLabel(item.createdAt));
        meta.setTextSize(10);
        meta.setTextColor(SettingsActivity.MUTED);
        meta.setPadding(0, activity.ui.dp(6), 0, 0);
        box.addView(meta);

        box.setOnClickListener(v -> showPersonaEditor(item, head));
        return box;
    }

    void showPersonaMenu(final PersonaStore.Item item, final TextView head) {
        final String[] actions = {"编辑", "使用这套", "删除"};
        new AlertDialog.Builder(activity)
                .setTitle(item.name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        showPersonaEditor(item, head);
                    } else if (which == 1) {
                        boolean ok = PersonaStore.apply(activity, item.name);
                        activity.status.setText(ok ? ("已切换到：" + item.name) : "切换失败");
                        renderPersonaList(head);
                    } else {
                        new AlertDialog.Builder(activity)
                                .setTitle("删除人格")
                                .setMessage("删除「" + item.name + "」？当前生效的正文不会被清空。")
                                .setPositiveButton("删除", (d2, w2) -> {
                                    boolean ok = PersonaStore.delete(activity, item.name);
                                    activity.status.setText(ok ? ("已删除：" + item.name) : "删除失败");
                                    renderPersonaList(head);
                                })
                                .setNegativeButton("取消", null).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 新建（existing == null）或编辑一套人格：名字 + 多行正文。 */
    void showPersonaEditor(final PersonaStore.Item existing, final TextView head) {
        final String activeBefore = PersonaStore.matchNameOf(activity, PersonaStore.currentText(activity));

        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = activity.ui.dp(16);
        form.setPadding(pad, activity.ui.dp(2), pad, 0);

        TextView nameLabel = new TextView(activity);
        nameLabel.setText("名字（1–" + PersonaStore.MAX_NAME + " 字）");
        nameLabel.setTextSize(11);
        nameLabel.setTextColor(SettingsActivity.MUTED);
        form.addView(nameLabel);

        final EditText nameIn = new EditText(activity);
        nameIn.setSingleLine(true);
        nameIn.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PersonaStore.MAX_NAME)});
        if (existing != null) nameIn.setText(existing.name);
        form.addView(nameIn);

        TextView textLabel = new TextView(activity);
        textLabel.setText("人格设定（≤" + PersonaStore.MAX_TEXT + " 字）");
        textLabel.setTextSize(11);
        textLabel.setTextColor(SettingsActivity.MUTED);
        textLabel.setPadding(0, activity.ui.dp(10), 0, 0);
        form.addView(textLabel);

        final EditText textIn = new EditText(activity);
        textIn.setGravity(Gravity.TOP | Gravity.START);
        textIn.setTextSize(13);
        textIn.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PersonaStore.MAX_TEXT)});
        textIn.setHint("你现在扮演……");
        if (existing != null) textIn.setText(existing.text);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, activity.ui.dp(240));
        form.addView(textIn, tlp);

        ScrollView scroller = new ScrollView(activity);
        scroller.addView(form);

        new AlertDialog.Builder(activity)
                .setTitle(existing == null ? "新建人格" : "编辑人格")
                .setView(scroller)
                .setPositiveButton("保存", (d, w) -> {
                    String name = nameIn.getText().toString().trim();
                    String text = textIn.getText().toString().trim();
                    if (text.isEmpty()) {
                        activity.status.setText("人格内容不能为空");
                        return;
                    }
                    boolean wasActive = existing != null && existing.name.equals(activeBefore);
                    boolean ok = PersonaStore.save(activity, name, text);
                    if (!ok) {
                        activity.status.setText("保存失败 · 名字不能为空、最多 "
                                + PersonaStore.MAX_PRESETS + " 套");
                        renderPersonaList(head);
                        return;
                    }
                    if (existing != null && !existing.name.equals(name)) {
                        PersonaStore.delete(activity, existing.name);
                    }
                    if (wasActive || existing == null) {
                        PersonaStore.apply(activity, name);
                    }
                    activity.status.setText("已保存人格：" + name);
                    renderPersonaList(head);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 创建时间；老库里没有时间戳时显示「创建时间未知」。 */
    String timeLabel(long createdAt) {
        if (createdAt <= 0L) return "创建时间未知";
        return java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, Locale.getDefault())
                .format(new java.util.Date(createdAt));
    }

}
