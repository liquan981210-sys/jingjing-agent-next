package fun.sdansku.jingjing;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.text.InputFilter;

/**
 * 设置页的控件工厂：卡片、分区标题、输入框、各种按钮与圆角背景。
 *
 * 从 {@link SettingsActivity} 拆出来是因为这些方法只负责「长什么样」，
 * 既不读写配置也不碰业务状态；抽成独立类后，活动本身只剩页面组装与事件绑定。
 */
final class SettingsUi {
    /** 宿主活动，同时充当 Context。 */
    private final Activity activity;

    /** 绑定宿主活动。 */
    SettingsUi(Activity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    void addKicker(LinearLayout parent, String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(9);
        tv.setLetterSpacing(0.15f);
        tv.setTextColor(SettingsActivity.MUTED);
        tv.setPadding(dp(2), dp(6), 0, dp(6));
        parent.addView(tv);
    }

    /** 分区分节标题：比 addKicker 更醒目，用来把设置页切成几组卡片。 */
    void addSection(LinearLayout parent, String title) {
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextSize(13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(SettingsActivity.ACCENT);
        t.setLetterSpacing(0.02f);
        t.setPadding(dp(2), dp(20), 0, dp(8));
        parent.addView(t);
    }

    LinearLayout card(LinearLayout parent) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        box.setBackground(roundedBox(SettingsActivity.CARD_BG, SettingsActivity.CARD_BORDER, 16, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        parent.addView(box, lp);
        return box;
    }

    EditText flatField(LinearLayout parent, String title, String text, int max, boolean single) {
        TextView lbl = new TextView(activity);
        lbl.setText(title);
        lbl.setTextSize(11);
        lbl.setTextColor(SettingsActivity.MUTED);
        lbl.setPadding(dp(2), dp(10), 0, dp(5));
        parent.addView(lbl);
        EditText view = new EditText(activity);
        view.setSingleLine(single);
        view.setTextSize(13);
        view.setTextColor(SettingsActivity.INK);
        view.setPadding(dp(12), dp(9), dp(12), dp(9));
        view.setBackground(roundedBox(SettingsActivity.INPUT_BG, SettingsActivity.CARD_BORDER, 12, 1));
        view.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        view.setText(text);
        parent.addView(view);
        return view;
    }

    LinearLayout buttonRow(LinearLayout parent) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        parent.addView(row, lp);
        return row;
    }

    void addRowButton(LinearLayout row, Button btn, float weight, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = rightMargin;
        row.addView(btn, lp);
    }

    Button primaryButton(String text, View.OnClickListener listener) {
        return pillButton(text, SettingsActivity.DARK_BTN, SettingsActivity.DARK_BTN_PRESSED, 0, 0xFFFFFFFF, listener);
    }

    Button outlineButton(String text, View.OnClickListener listener) {
        return pillButton(text, SettingsActivity.CARD_BG, SettingsActivity.SOFT_PILL, SettingsActivity.CARD_BORDER, SettingsActivity.INK, listener);
    }

    Button pillButton(String text, int bg, int bgPressed, int border, int fg, View.OnClickListener listener) {
        Button btn = new Button(activity);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextSize(12);
        btn.setTextColor(fg);
        btn.setStateListAnimator(null);
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        btn.setMinHeight(dp(36));
        btn.setBackground(pressableBox(bg, bgPressed, border, 20, border == 0 ? 0 : 1));
        if (listener != null) btn.setOnClickListener(listener);
        return btn;
    }

    Button circleButton(String symbol, View.OnClickListener listener) {
        Button btn = new Button(activity);
        btn.setText(symbol);
        btn.setAllCaps(false);
        btn.setTextSize(18);
        btn.setTextColor(SettingsActivity.INK);
        btn.setStateListAnimator(null);
        btn.setPadding(0, 0, 0, dp(2));
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(pressableBox(SettingsActivity.CARD_BG, SettingsActivity.SOFT_PILL, SettingsActivity.CARD_BORDER, 20, 1));
        btn.setOnClickListener(listener);
        return btn;
    }

    Drawable roundedBox(int bg, int stroke, int radiusDp, int strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(radiusDp));
        if (stroke != 0 && strokeDp > 0) gd.setStroke(dp(strokeDp), stroke);
        return gd;
    }

    Drawable pressableBox(int normal, int pressed, int stroke, int radiusDp, int strokeDp) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, roundedBox(pressed, stroke, radiusDp, strokeDp));
        sld.addState(new int[]{}, roundedBox(normal, stroke, radiusDp, strokeDp));
        return sld;
    }

    int dp(int n) {
        return Math.round(n * activity.getResources().getDisplayMetrics().density);
    }
}
