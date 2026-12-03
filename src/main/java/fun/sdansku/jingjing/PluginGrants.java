package fun.sdansku.jingjing;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件权限分级：声明(manifest.permissions) → 授权(用户确认) → 强制(未授权不把该插件工具暴露给模型)。
 *
 * 与鲸界Bridge 的分组对齐；只有**声明了 permissions** 的插件才受限，没声明的（含全部旧插件）
 * 默认放行，保证向后兼容、不打断既有功能。
 */
final class PluginGrants {
    /** 授权记录键：{pluginId: {granted:[...], version:"x"}}。 */
    private static final String KEY = "plugin_grants";

    private PluginGrants() {}

    /** 读取整份授权表。 */
    private static JSONObject load(SharedPreferences p /* 配置存储 */) {
        try {
            String raw = p.getString(KEY, "");
            return raw == null || raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** 写回授权表。 */
    private static void save(SharedPreferences p /* 配置存储 */, JSONObject o /* 授权表 */) {
        p.edit().putString(KEY, o.toString()).apply();
    }

    /** 该插件已授权的权限列表。 */
    static List<String> granted(SharedPreferences p, String pid) {
        List<String> out = new ArrayList<>();
        JSONObject g = load(p).optJSONObject(pid);
        JSONArray arr = g == null ? null : g.optJSONArray("granted");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, ""));
        }
        return out;
    }

    /** 该插件声明里还没被授权的权限。 */
    static List<String> missing(SharedPreferences p, String pid, JSONArray perms) {
        List<String> have = granted(p, pid);
        List<String> out = new ArrayList<>();
        if (perms == null) return out;
        for (int i = 0; i < perms.length(); i++) {
            String x = perms.optString(i, "").trim();
            if (!x.isEmpty() && !have.contains(x)) out.add(x);
        }
        return out;
    }

    /** 记录授权（按声明全量授权）。 */
    static void grant(SharedPreferences p, String pid, JSONArray perms, String version) {
        JSONObject root = load(p);
        JSONArray list = new JSONArray();
        if (perms != null) {
            for (int i = 0; i < perms.length(); i++) {
                String x = perms.optString(i, "").trim();
                if (!x.isEmpty()) list.put(x);
            }
        }
        try {
            root.put(pid, new JSONObject().put("granted", list).put("version", version == null ? "" : version));
            save(p, root);
        } catch (Exception ignored) {
        }
    }

    /** 某工具是否应被拦截：其所属插件声明了权限但还没全部授权时返回 true。 */
    static boolean blockedTool(SharedPreferences p, JSONArray manifests, String toolName) {
        if (manifests == null || toolName == null || toolName.isEmpty()) return false;
        for (int i = 0; i < manifests.length(); i++) {
            JSONObject man = manifests.optJSONObject(i);
            if (man == null) continue;
            JSONArray tn = man.optJSONArray("toolNames");
            boolean owns = false;
            if (tn != null) {
                for (int j = 0; j < tn.length(); j++) {
                    if (toolName.equals(tn.optString(j, ""))) { owns = true; break; }
                }
            }
            if (!owns) continue;
            JSONArray perms = man.optJSONArray("permissions");
            if (perms == null || perms.length() == 0) return false; // 没声明权限=不受限
            return !missing(p, man.optString("id", ""), perms).isEmpty();
        }
        return false;
    }

    /** 权限的中文说明（设置页展示用）；未知权限原样返回。 */
    static String describe(String perm /* 权限名 */) {
        switch (perm) {
            case "read-memory": return "读取机器人记忆";
            case "read-media": return "读取消息里的图片/文件";
            case "read-schedule": return "读取定时任务";
            case "read-knowledge": return "读取知识库";
            case "send": return "在会话里发消息/表情";
            case "send-proactive": return "主动发消息";
            case "mute": return "禁言群友";
            case "kick": return "踢出群友";
            case "write-memory": return "写入记忆";
            case "llm": return "调用模型(产生费用)";
            case "network": return "访问外部网络";
            case "exec": return "执行系统命令";
            case "fs-write": return "写插件目录外文件";
            case "persona": return "修改人设";
            default: return perm;
        }
    }

    /** 权限所属分组标签（用于按风险展示）。 */
    static String groupOf(String perm /* 权限名 */) {
        if (perm.startsWith("read-")) return "读取数据";
        if ("send".equals(perm) || "send-proactive".equals(perm)) return "发送消息";
        if ("mute".equals(perm) || "kick".equals(perm)) return "管理群成员";
        if ("write-memory".equals(perm) || "llm".equals(perm) || "network".equals(perm)) return "数据与模型";
        if ("exec".equals(perm) || "fs-write".equals(perm) || "persona".equals(perm)) return "系统级操作";
        return "其它";
    }
}
