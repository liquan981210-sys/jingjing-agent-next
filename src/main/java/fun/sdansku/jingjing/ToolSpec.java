package fun.sdansku.jingjing;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一个模型可见工具的声明：名字、说明、参数、是不是「慢工具」。
 *
 * 为什么要它：以前 tools() 和 executeTool() 各自写一串 if-else，
 * 每加一个工具要改三处，而且只支持单参数。
 * 现在工具只在这里声明一次，schema 生成、参数校验、分发全按声明走。
 */
final class ToolSpec {

    static final class Param {
        final String name;
        final String description;
        final boolean required;
        final int maxChars;

        Param(String name, String description, boolean required, int maxChars) {
            this.name = name;
            this.description = description;
            this.required = required;
            this.maxChars = maxChars;
        }

        static Param req(String name, String description, int maxChars) {
            return new Param(name, description, true, maxChars);
        }

        static Param opt(String name, String description, int maxChars) {
            return new Param(name, description, false, maxChars);
        }
    }

    final String name;
    final String description;
    /** 慢工具（联网/下载）开跑前先对使用者说一句「我看看」。 */
    final boolean slow;
    private final Param[] params;

    ToolSpec(String name, String description, boolean slow, Param... params) {
        this.name = name;
        this.description = description;
        this.slow = slow;
        this.params = params == null ? new Param[0] : params;
    }

    /** OpenAI function-calling 的 JSON schema 片段。 */
    JSONObject toJson() throws JSONException {
        JSONObject properties = new JSONObject();
        JSONArray required = new JSONArray();
        for (Param p : params) {
            properties.put(p.name, new JSONObject()
                    .put("type", "string").put("description", p.description));
            if (p.required) required.put(p.name);
        }
        return new JSONObject().put("type", "function").put("function", new JSONObject()
                .put("name", name).put("description", description)
                .put("parameters", new JSONObject().put("type", "object")
                        .put("properties", properties)
                        .put("required", required)
                        .put("additionalProperties", false)));
    }

    /**
     * 校验模型给的参数，并打包成 ToolContext.run 能用的单个字符串。
     *
     * 格式：只有一个必填参数时直接传值（老工具零改动）；
     * 多参数时传 `k1=v1\tk2=v2`，用 {@link #unpack} 还原。
     * 多出来的字段一律拒绝，防止模型夹带没声明的东西。
     */
    String normalize(JSONObject args) throws JSONException {
        if (args == null) throw new JSONException("no args");
        StringBuilder packed = new StringBuilder();
        int requiredSeen = 0;
        int requiredTotal = 0;
        for (Param p : params) if (p.required) requiredTotal++;
        java.util.Iterator<String> keys = args.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Param match = null;
            for (Param p : params) if (p.name.equals(key)) { match = p; break; }
            if (match == null) throw new JSONException("unexpected argument: " + key);
            Object raw = args.opt(key);
            if (raw == JSONObject.NULL) {
                if (match.required) throw new JSONException("missing: " + key);
                continue;
            }
            if (!(raw instanceof String)) throw new JSONException("not a string: " + key);
            String v = ((String) raw).trim();
            if (match.required && v.isEmpty()) throw new JSONException("empty: " + key);
            if (v.length() > match.maxChars) throw new JSONException("too long: " + key);
            for (int ci = 0; ci < v.length(); ci++) {
                char ch = v.charAt(ci);
                if (Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t') {
                    throw new JSONException("control char in: " + key);
                }
            }
            if (match.required) requiredSeen++;
            if (packed.length() > 0) packed.append('\t');
            packed.append(key).append('=').append(escapeVal(v));
        }
        if (requiredSeen != requiredTotal) throw new JSONException("missing required argument");
        // 单必填且无选填：直接传裸值，老的 ToolContext 实现不用改
        if (params.length == 1) {
            int eq = packed.indexOf("=");
            return eq < 0 ? "" : unescapeVal(packed.substring(eq + 1));
        }
        return packed.toString();
    }

    /** {@link #normalize} 的逆操作；不是打包格式就返回 null。 */
    static java.util.Map<String, String> unpack(String packed) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        if (packed == null) return out;
        for (String pair : packed.split("\t")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) return null;
            out.put(pair.substring(0, eq), unescapeVal(pair.substring(eq + 1)));
        }
        return out;
    }

    /** 值转义：\\ \t \n \r 转成字面量，避免与多参数分隔符 \t 冲突。 */
    private static String escapeVal(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\') b.append("\\\\");
            else if (ch == '\t') b.append("\\t");
            else if (ch == '\n') b.append("\\n");
            else if (ch == '\r') b.append("\\r");
            else b.append(ch);
        }
        return b.toString();
    }

    /** 值还原：escapeVal 的逆操作。 */
    private static String unescapeVal(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char nx = s.charAt(++i);
                if (nx == 't') b.append('\t');
                else if (nx == 'n') b.append('\n');
                else if (nx == 'r') b.append('\r');
                else if (nx == '\\') b.append('\\');
                else { b.append('\\').append(nx); }
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }
}
