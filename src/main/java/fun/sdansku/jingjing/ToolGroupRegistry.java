package fun.sdansku.jingjing;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 工具分组：常驻核心组 + 扩展组。
 *
 * <p>tools 数组只允许「尾部追加」，核心组顺序固定，扩展组按启用先后追加，
 * 这样 system + 历史消息这段前缀不会因为工具表抖动而失效。
 *
 * <p>media / wechat 两组在条件满足时自动进入（保持表情、拍一拍、@人这些手感），
 * files / ubuntu 需要模型显式 enable_tools 才展开。
 */
final class ToolGroupRegistry {

    static final String TOOL_ENABLE_TOOLS = "enable_tools";

    static final String GROUP_CORE = "core";
    static final String GROUP_MEDIA = "media";
    static final String GROUP_WECHAT = "wechat";
    static final String GROUP_FILES = "files";
    static final String GROUP_UBUNTU = "ubuntu";

    /** 条件满足就自动展开的扩展组；其余组必须 enable_tools 显式启用。 */
    private static final Set<String> AUTO_GROUPS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(GROUP_MEDIA, GROUP_WECHAT)));

    /** 组名 -> 组内工具名。core 永远排在第一位。 */
    private static final Map<String, Set<String>> GROUPS = new LinkedHashMap<>();

    static {
        GROUPS.put(GROUP_CORE, set(
                TOOL_ENABLE_TOOLS, "list_tools", "current_time", "calculate",
                "search_memory", "search_kb", "remember_fact",
                "fs_list", "fs_read", "fs_write", "fetch_file", "send_file_text",
                "web_search", "web_fetch", "weather", "chat_history",
                "send_document", "send_messages", "no_reply"));
        GROUPS.put(GROUP_MEDIA, set("send_image", "generate_image", "send_emoji", "send_impression"));
        GROUPS.put(GROUP_WECHAT, set("pat_back", "pat_someone", "at_someone", "revoke_last", "room_members"));
        GROUPS.put(GROUP_FILES, set("write_plugin"));
        GROUPS.put(GROUP_UBUNTU, set("skill_run"));
    }

    private ToolGroupRegistry() {
    }

    private static Set<String> set(String... names) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(names)));
    }

    /** 本轮起始组：核心组 + 条件已满足的自动组。 */
    static LinkedHashSet<String> initialGroups(ModelClient.ToolContext ctx) {
        LinkedHashSet<String> groups = new LinkedHashSet<>();
        groups.add(GROUP_CORE);
        for (String group : AUTO_GROUPS) {
            if (anyEnabled(group, ctx)) {
                groups.add(group);
            }
        }
        return groups;
    }

    private static boolean anyEnabled(String group, ModelClient.ToolContext ctx) {
        Set<String> names = GROUPS.get(group);
        if (names == null) {
            return false;
        }
        for (String name : names) {
            ToolSpec spec = ToolRegistry.find(name);
            if (spec != null && ToolRegistry.enabled(spec, ctx)) {
                return true;
            }
        }
        return false;
    }

    /** 该工具当前是否允许出现在 tools 数组里（能力条件由 ToolRegistry.enabled 另行判断）。 */
    static boolean allowTool(String name, Set<String> groups) {
        if (name == null || groups == null) {
            return false;
        }
        if (ToolRegistry.isRemote(name)) {
            return groups.contains(GROUP_UBUNTU);
        }
        boolean known = false;
        for (Map.Entry<String, Set<String>> entry : GROUPS.entrySet()) {
            if (!entry.getValue().contains(name)) {
                continue;
            }
            known = true;
            if (groups.contains(entry.getKey())) {
                return true;
            }
        }
        return !known && groups.contains(GROUP_CORE);
    }

    /** enable_tools 工具声明；enum 只列四个扩展组，不暴露 core。 */
    static JSONObject enableToolsSchema() throws org.json.JSONException {
        JSONArray enumValues = new JSONArray();
        enumValues.put(GROUP_MEDIA);
        enumValues.put(GROUP_WECHAT);
        enumValues.put(GROUP_FILES);
        enumValues.put(GROUP_UBUNTU);

        JSONObject items = new JSONObject();
        items.put("type", "array");
        items.put("description", "要启用的扩展工具组，可一次给多个。");
        items.put("items", new JSONObject().put("type", "string").put("enum", enumValues));

        JSONObject properties = new JSONObject();
        properties.put("groups", items);

        JSONObject parameters = new JSONObject();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", new JSONArray().put("groups"));

        JSONObject function = new JSONObject();
        function.put("name", TOOL_ENABLE_TOOLS);
        function.put("description",
                "按需启用扩展工具组：media(发图/生图/发表情)、wechat(拍人/@人/撤回/查群成员)、"
                        + "files(写插件/写文档)、ubuntu(本地技能与 Linux 工具箱)。"
                        + "只有在当前工具列表里找不到需要的工具时才调用。");
        function.put("parameters", parameters);

        return new JSONObject().put("type", "function").put("function", function);
    }

    /** 处理 enable_tools 调用，把合法组加入本轮集合，返回给模型的回执。 */
    static String executeEnable(String arguments, LinkedHashSet<String> groups) {
        try {
            Object parsed = new org.json.JSONTokener(arguments).nextValue();
            if (!(parsed instanceof JSONObject)) {
                return "{\"error\":\"Invalid enable_tools arguments.\"}";
            }
            JSONArray requested = ((JSONObject) parsed).optJSONArray("groups");
            JSONArray added = new JSONArray();
            JSONArray ignored = new JSONArray();
            if (requested != null) {
                for (int i = 0; i < requested.length(); i++) {
                    String name = requested.optString(i, "");
                    if (!GROUPS.containsKey(name) || GROUP_CORE.equals(name)) {
                        ignored.put(name);
                    } else if (groups.add(name)) {
                        added.put(name);
                    }
                }
            }
            JSONObject out = new JSONObject();
            out.put("result", added.length() == 0
                    ? "这些工具组已经启用，可直接调用对应工具。"
                    : "已启用工具组：" + join(added) + "。下一步即可调用对应工具。");
            if (ignored.length() > 0) {
                out.put("ignored", ignored);
            }
            out.put("enabled", join(JSONArrayOf(groups)));
            return out.toString();
        } catch (Exception e) {
            return "{\"error\":\"Invalid enable_tools arguments.\"}";
        }
    }

    private static String join(JSONArray values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(values.optString(i));
        }
        return sb.toString();
    }

    private static JSONArray JSONArrayOf(Set<String> values) {
        JSONArray out = new JSONArray();
        for (String v : values) {
            out.put(v);
        }
        return out;
    }
}