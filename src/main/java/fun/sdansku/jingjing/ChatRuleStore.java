package fun.sdansku.jingjing;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Iterator;

/**
 * Per-chat overrides stored in prefs ("wechat_chat_rules") as JSON:
 * { "<talker>": { "mode": "default|auto|preview|off", "persona": "..." } }.
 */
final class ChatRuleStore {
    static final String PREF_KEY = "wechat_chat_rules";
    static final String MODE_DEFAULT = "default";
    static final String MODE_AUTO = "auto";
    static final String MODE_PREVIEW = "preview";
    static final String MODE_OFF = "off";

    static final class Rule {
        final String mode;
        final String persona;

        Rule(String mode, String persona) {
            this.mode = normalizeMode(mode);
            this.persona = persona == null ? "" : persona.trim();
        }

        boolean isDefault() {
            return MODE_DEFAULT.equals(mode) && persona.isEmpty();
        }
    }

    private ChatRuleStore() {}

    static Rule get(SharedPreferences prefs, String talker) {
        if (prefs == null || talker == null || talker.trim().isEmpty()) {
            return new Rule(MODE_DEFAULT, "");
        }
        String key = stripAccount(talker);
        try {
            JSONObject root = readRoot(prefs);
            JSONObject o = root.optJSONObject(key);
            if (o == null && !key.equals(talker)) o = root.optJSONObject(talker);
            if (o == null) return new Rule(MODE_DEFAULT, "");
            return new Rule(o.optString("mode", MODE_DEFAULT), o.optString("persona", ""));
        } catch (Throwable ignored) {
            return new Rule(MODE_DEFAULT, "");
        }
    }

    static void put(SharedPreferences prefs, String talker, String mode, String persona) {
        if (prefs == null || talker == null || talker.trim().isEmpty()) return;
        String key = stripAccount(talker);
        Rule rule = new Rule(mode, persona);
        try {
            JSONObject root = readRoot(prefs);
            if (rule.isDefault()) {
                root.remove(key);
            } else {
                JSONObject o = new JSONObject();
                o.put("mode", rule.mode);
                if (!rule.persona.isEmpty()) o.put("persona", cap(rule.persona, 4000));
                root.put(key, o);
            }
            // Trim empty keys just in case
            Iterator<String> it = root.keys();
            while (it.hasNext()) {
                if (root.optJSONObject(it.next()) == null) it.remove();
            }
            prefs.edit().putString(PREF_KEY, root.toString()).apply();
        } catch (Throwable ignored) {}
    }

    static String modeLabel(String mode) {
        if (MODE_AUTO.equals(mode)) return "自动发送";
        if (MODE_PREVIEW.equals(mode)) return "仅预览";
        if (MODE_OFF.equals(mode)) return "静音";
        return "跟随全局";
    }

    private static JSONObject readRoot(SharedPreferences prefs) {
        String raw = prefs.getString(PREF_KEY, "");
        if (raw == null || raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static String stripAccount(String raw) {
        String t = raw.trim();
        int bar = t.lastIndexOf('|');
        return bar >= 0 ? t.substring(bar + 1) : t;
    }

    private static String normalizeMode(String m) {
        if (MODE_AUTO.equals(m) || MODE_PREVIEW.equals(m) || MODE_OFF.equals(m)) return m;
        return MODE_DEFAULT;
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
