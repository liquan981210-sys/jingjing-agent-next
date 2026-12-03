package fun.sdansku.jingjing;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native credential and model vault editor. Kept in native code so API keys
 * never enter WebView JS memory; styled to match gbot-ui's quiet minimalism.
 */
public final class SettingsActivity extends Activity {
    static final int BG_PAPER = 0xFFF7F6F2;
    /** 控件工厂，所有视图都由它创建。 */
    SettingsUi ui;
    /** 插件配置区。 */
    SettingsPlugins plugins;
    /** 人格管理区。 */
    SettingsPersona persona;
    /** 各子页面组装。 */
    SettingsSections sections;
    /** 主页导航与摘要。 */
    SettingsHome home;
    static final int CARD_BG = 0xFFEFEEE9;
    static final int CARD_BORDER = 0xFFE2E0D9;
    static final int INPUT_BG = 0xFFF4F3EE;
    static final int INK = 0xFF191919;
    static final int MUTED = 0xFF8C8C8C;
    static final int DARK_BTN = 0xFFA0553F;
    static final int DARK_BTN_PRESSED = 0xFF8A4635;
    static final int SOFT_PILL = 0xFFEDEBE4;
    static final int ACCENT = 0xFFA0553F;

    final ExecutorService worker = Executors.newSingleThreadExecutor();
    ConfigVault vault;
    TextView status;
    EditText endpoint, model, key;
    LinearLayout personaListBox;
    TextView personaHead;
    Button models, probeButton;
    /** 插件配置卡片：字段容器、清单缓存（当前 /tools 返回的 plugins 数组）。 */
    LinearLayout pluginFieldsBox;
    Button pluginEventsButton;
    JSONArray pluginManifestCache;
    /** GET /config 的 config 对象；失败时为 null，字段就回落到 schema 默认值。 */
    JSONObject pluginConfigCache;
    /** pluginId -> key -> 当前值（bool 用 Boolean，enum 用 String）。 */
    final Map<String, Map<String, Object>> pluginValues = new HashMap<>();
    /** pluginId -> key -> 输入框（int / string 保存时现读）。 */
    final Map<String, Map<String, EditText>> pluginEdits = new HashMap<>();
    /** 主页行式菜单容器（ScrollView）与子页容器（FrameLayout，初始 GONE）。 */
    ScrollView homePanel;
    FrameLayout subPanel;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new SettingsUi(this); // 控件工厂，后续所有视图都由它创建
        plugins = new SettingsPlugins(this);
        persona = new SettingsPersona(this);
        sections = new SettingsSections(this);
        home = new SettingsHome(this);
        vault = new ConfigVault(this);
        try { startService(new Intent(this, WechatService.class)); } catch (RuntimeException ignored) {}

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(BG_PAPER);
        getWindow().setNavigationBarColor(BG_PAPER);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG_PAPER);

        homePanel = new ScrollView(this);
        homePanel.setBackgroundColor(BG_PAPER);
        root.addView(homePanel, new FrameLayout.LayoutParams(-1, -1));

        subPanel = new FrameLayout(this);
        subPanel.setBackgroundColor(BG_PAPER);
        subPanel.setVisibility(View.GONE);
        root.addView(subPanel, new FrameLayout.LayoutParams(-1, -1));

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        root.requestApplyInsets();

        // 老的长正文只迁一次库（幂等）；先迁好，主页「人格库」副标题才准。
        PersonaStore.migrateIfNeeded(this);
        home.showHome();
    }

    /**
     * 子页：先清空 subPanel 再重建，避免重复叠加。返回「‹」回主页。
     * 表单块原样搬在各 section*() 方法里，控件、按钮、worker 调用与文案都不变。
     */
    void showSection(String key) {
        subPanel.removeAllViews();
        homePanel.setVisibility(View.GONE);
        subPanel.setVisibility(View.VISIBLE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG_PAPER);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24));
        scroll.addView(page, new FrameLayout.LayoutParams(-1, -2));
        subPanel.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        home.addTopBar(page, sectionTitle(key), v -> home.showHome());
        home.addStatus(page, "");

        if ("main_model".equals(key)) {
            sections.sectionMainModel(page);
        } else if ("backup".equals(key)) {
            sections.sectionBackup(page);
        } else if ("image_gen".equals(key)) {
            sections.sectionImageGen(page);
        } else if ("voice".equals(key)) {
            sections.sectionVoice(page);
        } else if ("persona".equals(key)) {
            sections.sectionPersona(page);
        } else if ("talk_value".equals(key)) {
            sections.sectionTalkValue(page);
        } else if ("placeholder".equals(key)) {
            sections.sectionPlaceholder(page);
        } else if ("plugins".equals(key)) {
            sections.sectionPlugins(page);
        } else if ("sync_handshake".equals(key)) {
            sections.sectionHandshake(page);
        } else if ("update".equals(key)) {
            sections.sectionUpdate(page);
        } else {
            home.showHome();
            return;
        }

        scroll.scrollTo(0, 0);
        page.setFocusableInTouchMode(true);
        page.requestFocus();
    }

    /** 子页标题用主页的分区名，子页里的 kicker 仍标明具体是哪个块。 */
    String sectionTitle(String key) {
        if ("main_model".equals(key) || "backup".equals(key)) return "模型接入";
        if ("image_gen".equals(key) || "voice".equals(key)) return "生成与语音";
        if ("persona".equals(key)) return "对话与人设";
        if ("talk_value".equals(key) || "placeholder".equals(key)) return "群聊细节";
        if ("sync_handshake".equals(key)) return "连接";
        if ("plugins".equals(key)) return "扩展";
        if ("update".equals(key)) return "关于";
        return "模型与密钥安全配置";
    }

    /** 系统返回键：在子页时先回主页，不在主页时才真的退出。 */
    @Override public void onBackPressed() {
        if (subPanel != null && subPanel.getVisibility() == View.VISIBLE) {
            home.showHome();
            return;
        }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }

    void fetchModels() {
        pickModel(models, endpoint, key, model, "主模型", () -> vault.apiKey());
    }

    /**
     * 通用「拉模型列表」：主模型、备用、生图、STT、TTS 共用一条。
     * 密钥优先用界面上刚填的（还没保存的那份），留空才去保险库取。
     */
    void pickModel(Button trigger, EditText urlField, EditText keyField,
                           EditText targetField, String label,
                           java.util.concurrent.Callable<String> fallbackKey) {
        if (urlField == null || targetField == null) return;
        String url = urlField.getText().toString().trim();
        String entered = keyField == null ? "" : keyField.getText().toString().trim();
        String token = entered;
        if (token.isEmpty() && fallbackKey != null) {
            try { token = fallbackKey.call(); }
            catch (Exception e) { token = ""; }
        }
        if (url.isEmpty() || token == null || token.isEmpty()) {
            status.setText(label + " · 请先填写接口地址和密钥");
            return;
        }
        final String targetUrl = url, secret = token;
        if (trigger != null) trigger.setEnabled(false);
        status.setText(label + " · 获取模型列表中…");
        worker.execute(() -> {
            try {
                List<String> ids = ModelProbe.models(targetUrl, secret);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    if (trigger != null) trigger.setEnabled(true);
                    status.setText(label + " · 已获取 " + ids.size() + " 个模型");
                    new AlertDialog.Builder(this).setTitle("选择" + label)
                            .setItems(ids.toArray(new String[0]),
                                    (d, w) -> targetField.setText(ids.get(w)))
                            .setNegativeButton("取消", null).show();
                });
            } catch (Exception e) {
                String note = e instanceof IllegalArgumentException
                        ? "获取失败 · 请检查接口地址与密钥"
                        : "获取失败 · 请检查接口、密钥和网络";
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    if (trigger != null) trigger.setEnabled(true);
                    status.setText(label + " · " + note);
                });
            }
        });
    }

    void probeEndpoint() {
        String url = endpoint.getText().toString().trim();
        String token;
        try {
            if (url.isEmpty()) url = vault.endpoint();
            String entered = key.getText().toString().trim();
            token = entered.isEmpty() ? vault.apiKey() : entered;
        } catch (RuntimeException e) { status.setText("请重新填写密钥"); return; }
        if (url.isEmpty() || token.isEmpty()) { status.setText("请先填写接口地址和密钥"); return; }
        final String target = url, secret = token;
        probeButton.setEnabled(false);
        status.setText("测试连接中…");
        worker.execute(() -> {
            String note;
            try { note = ModelProbe.probe(target, secret); }
            catch (IllegalArgumentException e) { note = "连接失败 · 请检查接口地址与密钥"; }
            catch (Exception e) { note = "连接失败 · 请检查接口、密钥和网络"; }
            final String text = note;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                probeButton.setEnabled(true);
                status.setText(text);
            });
        });
    }

    // ---- 插件配置：C3 schema 驱动 UI ----

    String appVersionLabel() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return (v == null || v.isEmpty()) ? "未知" : v;
        } catch (Exception e) { return "未知"; }
    }

    String pref(String name, String fallback) {
        return getSharedPreferences("agent_config", MODE_PRIVATE).getString(name, fallback);
    }

}
