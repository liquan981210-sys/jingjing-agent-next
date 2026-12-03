package fun.sdansku.jingjing;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.TextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;

/**
 * 设置页的插件配置区：拉取 /tools 清单与 /config，按 schema 动态建字段，再把用户改动写回。
 *
 * 从 {@link SettingsActivity} 拆出来是因为这块是唯一会跟远端 skills 服务打交道的设置项，
 * 生命周期与缓存（清单、配置、各字段当前值）自成一套；活动本身只负责把卡片挂上去。
 *
 * 与宿主共享状态（状态栏文字、后台线程、各缓存容器），因此直接持有活动引用。
 */
final class SettingsPlugins {
    /** 宿主活动，用于访问共享状态与创建视图。 */
    private final SettingsActivity activity;

    /** 绑定宿主活动。 */
    SettingsPlugins(SettingsActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    /** 事件推送开关，默认关；老数据若存成字符串也宽松读一次，绝不抛 ClassCastException。 */
    boolean eventsEnabled(SharedPreferences p) {
        if (p == null) return false;
        try {
            return p.getBoolean(RemoteTools.PREF_EVENTS_ON, false);
        } catch (ClassCastException e) {
            String s = p.getString(RemoteTools.PREF_EVENTS_ON, "");
            if (s == null) return false;
            String t = s.trim();
            return "true".equalsIgnoreCase(t) || "1".equals(t) || "on".equalsIgnoreCase(t);
        }
    }

    String eventsButtonLabel(SharedPreferences p) {
        return eventsEnabled(p) ? "事件推送：已开启" : "事件推送：已关闭";
    }

    /** 强制拉取最新 /tools 清单 + GET /config，回主线程按 schema 重建字段。 */
    void loadPlugins(final Button trigger) {
        if (trigger != null) trigger.setEnabled(false);
        activity.status.setText("读取插件清单中…");
        activity.worker.execute(() -> {
            JSONArray mans;
            JSONObject cfg = null;
            try {
                SharedPreferences sp = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
                RemoteTools.refresh(activity, sp);
                mans = RemoteTools.pluginManifests();
            } catch (Exception e) {
                mans = null;
            }
            try {
                cfg = RemoteTools.fetchConfig(activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE));
            } catch (Exception ignored) {}
            final JSONArray fMans = mans;
            final JSONObject fCfg = cfg;
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || activity.isFinishing()) return;
                if (trigger != null) trigger.setEnabled(true);
                if (fMans == null) { activity.status.setText("插件清单读取失败"); return; }
                activity.pluginManifestCache = fMans;
                activity.pluginConfigCache = fCfg;
                int fields = renderPluginFields();
                if (fMans.length() == 0) {
                    activity.status.setText("插件清单为空 · " + RemoteTools.statusText());
                } else {
                    activity.status.setText("插件清单已载入 · " + fMans.length() + " 个插件 / "
                            + fields + " 个配置项" + (fCfg == null ? "（当前配置读取失败，按默认值显示）" : ""));
                }
            });
        });
    }

    /** 清空并按 schema 重建所有插件字段；返回渲染出的配置项数量。 */
    int renderPluginFields() {
        if (activity.pluginFieldsBox == null) return 0;
        activity.pluginFieldsBox.removeAllViews();
        activity.pluginValues.clear();
        activity.pluginEdits.clear();
        final JSONArray mans = activity.pluginManifestCache;
        if (mans == null) {
            addPluginNote("尚未读取插件清单 · 点「刷新插件」");
            return 0;
        }
        int count = 0;
        for (int i = 0; i < mans.length(); i++) {
            JSONObject man = mans.optJSONObject(i);
            if (man == null) continue;
            String pid = man.optString("id", "");
            if (pid.isEmpty()) continue;
            String label = man.optString("label", pid);
            String version = man.optString("version", "");

            TextView head = new TextView(activity);
            head.setText(version.isEmpty() ? label : (label + " · v" + version));
            head.setTextSize(12);
            head.setTypeface(Typeface.DEFAULT_BOLD);
            head.setTextColor(SettingsActivity.INK);
            head.setPadding(activity.ui.dp(2), activity.ui.dp(10), 0, 0);
            activity.pluginFieldsBox.addView(head);
            renderPluginPermissions(man, pid, version);

            JSONArray fields = man.optJSONArray("config");
            if (fields == null || fields.length() == 0) {
                addPluginNote("（无可配置项）");
                continue;
            }
            JSONObject cur = currentPluginConfig(pid);
            final Map<String, Object> vals = new HashMap<>();
            Map<String, EditText> edits = new HashMap<>();
            activity.pluginValues.put(pid, vals);
            activity.pluginEdits.put(pid, edits);

            for (int f = 0; f < fields.length(); f++) {
                JSONObject field = fields.optJSONObject(f);
                if (field == null) continue;
                final String key = field.optString("key", "");
                if (key.isEmpty()) continue;
                String type = field.optString("type", "string").toLowerCase(Locale.ROOT);
                final String fieldLabel = field.optString("label", key);
                String title = fieldLabel + "（" + key + "）";

                if ("bool".equals(type) || "boolean".equals(type)) {
                    boolean def = field.optBoolean("default", false);
                    boolean value = cur == null ? def : cur.optBoolean(key, def);
                    vals.put(key, value);
                    CheckBox cb = new CheckBox(activity);
                    cb.setText(title);
                    cb.setTextSize(12);
                    cb.setTextColor(SettingsActivity.INK);
                    cb.setPadding(activity.ui.dp(2), activity.ui.dp(8), 0, 0);
                    cb.setChecked(value);
                    cb.setOnCheckedChangeListener((btn, checked) -> vals.put(key, checked));
                    activity.pluginFieldsBox.addView(cb);
                    count++;
                } else if ("enum".equals(type)) {
                    JSONArray opts = field.optJSONArray("options");
                    final String[] options = new String[opts == null ? 0 : opts.length()];
                    for (int o = 0; o < options.length; o++) options[o] = opts.optString(o, "");
                    String def = defaultText(field);
                    String value = cur == null ? def : cur.optString(key, def);
                    vals.put(key, value);
                    final EditText showing = activity.ui.flatField(activity.pluginFieldsBox, title, value, 256, true);
                    showing.setFocusable(false);
                    showing.setCursorVisible(false);
                    showing.setClickable(true);
                    showing.setOnClickListener(v -> {
                        if (options.length == 0) {
                            activity.status.setText(fieldLabel + " · 没有可选值");
                            return;
                        }
                        new AlertDialog.Builder(activity).setTitle(fieldLabel)
                                .setItems(options, (d, w) -> {
                                    showing.setText(options[w]);
                                    vals.put(key, options[w]);
                                })
                                .setNegativeButton("取消", null).show();
                    });
                    count++;
                } else if ("int".equals(type)) {
                    int def = field.optInt("default", 0);
                    int value = cur == null ? def : cur.optInt(key, def);
                    EditText et = activity.ui.flatField(activity.pluginFieldsBox, title, String.valueOf(value), 12, true);
                    et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                    edits.put(key, et);
                    count++;
                } else {
                    String value = cur == null ? defaultText(field) : cur.optString(key, defaultText(field));
                    EditText et = activity.ui.flatField(activity.pluginFieldsBox, title, value, 4000, true);
                    edits.put(key, et);
                    count++;
                }
            }
        }
        return count;
    }

    /** 插件权限：按风险分组展示；有未授权项时给「授权」按钮（照 BG 的声明→授权→强制）。 */
    void renderPluginPermissions(JSONObject man /* 插件清单 */, String pid /* 插件 id */, String version /* 版本 */) {
        JSONArray perms = man.optJSONArray("permissions");
        if (perms == null || perms.length() == 0) return; // 没声明权限=不受限，不展示
        SharedPreferences p = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        List<String> miss = PluginGrants.missing(p, pid, perms);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < perms.length(); i++) {
            String perm = perms.optString(i, "").trim();
            if (perm.isEmpty()) continue;
            if (sb.length() > 0) sb.append("、");
            sb.append(PluginGrants.describe(perm)).append("（").append(PluginGrants.groupOf(perm)).append("）");
        }
        TextView tv = new TextView(activity);
        tv.setTextSize(11);
        tv.setTextColor(miss.isEmpty() ? SettingsActivity.MUTED : SettingsActivity.ACCENT);
        tv.setPadding(activity.ui.dp(2), activity.ui.dp(4), 0, 0);
        tv.setText(miss.isEmpty() ? ("✓ 权限已授权：" + sb) : ("⚠ 待确认权限：" + sb));
        activity.pluginFieldsBox.addView(tv);
        if (!miss.isEmpty()) {
            LinearLayout row = activity.ui.buttonRow(activity.pluginFieldsBox);
            Button ok = activity.ui.outlineButton("授权「" + man.optString("label", pid) + "」", v -> {
                PluginGrants.grant(p, pid, perms, version);
                activity.status.setText("已授权插件：" + pid + " · 正在重新载入工具");
                loadPlugins(null); // 授权后重新拉工具，让被拦截的插件工具重新出现
            });
            activity.ui.addRowButton(row, ok, 1f, 0);
        }
    }

    void addPluginNote(String text) {
        TextView tv = new TextView(activity);
        tv.setTextSize(11);
        tv.setTextColor(SettingsActivity.MUTED);
        tv.setPadding(activity.ui.dp(2), activity.ui.dp(6), 0, 0);
        tv.setText(text);
        activity.pluginFieldsBox.addView(tv);
    }

    JSONObject currentPluginConfig(String pid) {
        JSONObject cfg = activity.pluginConfigCache;
        if (cfg == null) return null;
        JSONObject plugins = cfg.optJSONObject("plugins");
        if (plugins == null) return null;
        return plugins.optJSONObject(pid);
    }

    String defaultText(JSONObject field) {
        Object def = field.opt("default");
        return (def == null || def == JSONObject.NULL) ? "" : String.valueOf(def);
    }

    /** 只在 activity.worker 线程取字段值、构造 patch，最后 POST /config。 */
    void savePluginConfig() {
        final JSONArray mans = activity.pluginManifestCache;
        if (mans == null) { activity.status.setText("请先点「刷新插件」读取清单"); return; }
        activity.status.setText("保存插件配置中…");
        activity.worker.execute(() -> {
            boolean ok;
            try {
                JSONObject patch = new JSONObject();
                JSONObject plugins = new JSONObject();
                for (int i = 0; i < mans.length(); i++) {
                    JSONObject man = mans.optJSONObject(i);
                    if (man == null) continue;
                    String pid = man.optString("id", "");
                    if (pid.isEmpty()) continue;
                    JSONArray fields = man.optJSONArray("config");
                    if (fields == null || fields.length() == 0) continue;
                    Map<String, Object> vals = activity.pluginValues.get(pid);
                    Map<String, EditText> edits = activity.pluginEdits.get(pid);
                    JSONObject one = new JSONObject();
                    for (int f = 0; f < fields.length(); f++) {
                        JSONObject field = fields.optJSONObject(f);
                        if (field == null) continue;
                        String key = field.optString("key", "");
                        if (key.isEmpty()) continue;
                        String type = field.optString("type", "string").toLowerCase(Locale.ROOT);
                        Object held = vals == null ? null : vals.get(key);
                        EditText et = edits == null ? null : edits.get(key);
                        if ("bool".equals(type) || "boolean".equals(type)) {
                            boolean v = held instanceof Boolean
                                    ? ((Boolean) held).booleanValue() : field.optBoolean("default", false);
                            one.put(key, v);
                        } else if ("enum".equals(type)) {
                            one.put(key, held instanceof String ? (String) held : defaultText(field));
                        } else if ("int".equals(type)) {
                            int def = field.optInt("default", 0);
                            String raw = et == null ? "" : et.getText().toString().trim();
                            int v = def;
                            if (!raw.isEmpty()) {
                                try { v = Integer.parseInt(raw); }
                                catch (NumberFormatException nfe) { v = def; }
                            }
                            one.put(key, v);
                        } else {
                            one.put(key, et == null ? defaultText(field) : et.getText().toString());
                        }
                    }
                    plugins.put(pid, one);
                }
                patch.put("plugins", plugins);
                ok = RemoteTools.postConfig(activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE), patch);
            } catch (Exception e) {
                ok = false;
            }
            final boolean sent = ok;
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || activity.isFinishing()) return;
                activity.status.setText(sent ? "插件配置已保存（热加载生效）" : "插件配置保存失败（工具箱未连接？）");
            });
        });
    }

}
