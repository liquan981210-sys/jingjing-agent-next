package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;


/** 仅查询当前会话历史和成员，并执行按原账号授权的技能。 */
final class ReplyQueries {
    /** 应用环境，仅用于读取当前任务资料。 */
    final Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 每次读取和副作用都重新验证的任务宿主。 */
    final ReplyBoundaryHost host /* 带身份门禁的宿主接口 */;
    /** 授权必须绑定的任务原始账号。 */
    final String taskAccount /* 任务绑定的原始微信账号 */;
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 创建当前任务的工具读取器。 */
    ReplyQueries(Context context /* 应用环境，用于本地存储与素材读取 */, ReplyBoundaryHost host /* 带身份门禁的宿主接口 */, String account /* 入站微信账号，禁止缓存补齐 */) {
        this.context = context; this.host = host; this.taskAccount = account;
    }
    /** 第 2 层：主动拍一拍。只能拍当前会话或白名单会话里的人，且只有管理员能触发。 */
    String runPatSomeone(String arg /* 规范化工具参数 */, String account /* 入站微信账号，禁止缓存补齐 */, String currentTalker /* 工具发起会话 */, String id /* 当前操作或消息关联标识 */) {
        java.util.Map<String, String> a = ToolSpec.unpack(arg);
        if (a == null) return "参数格式不对。";
        String user /* 目标用户身份 */ = a.get("user");
        if (user == null || !user.matches("[A-Za-z0-9_@.\\-]{3,64}")) return "要拍的人的 wxid 不对，先用 room_members 查一下。";
        String talker /* 原始会话目标 */ = a.get("talker");
        if (talker == null || talker.trim().isEmpty() || "here".equalsIgnoreCase(talker.trim())
                || "当前".equals(talker.trim())) talker = currentTalker;
        if (talker == null || talker.isEmpty()) return "不知道在哪个会话拍。";
        boolean isCurrent = talker.equals(currentTalker);
        boolean allowed = isCurrent && host.readAllowed(talker);
        if (!allowed) return "这个会话不在白名单里。";
        // 私聊只能拍对方：私聊里对方 wxid 就是 talker 本身
        if (!talker.endsWith("@chatroom") && !talker.equals(user)) {
            return "私聊只能拍对方一个人，不用指定别人。";
        }
        boolean ok /* 当前操作提交结果 */ = host.sendPatSync("pat_tool_" + System.currentTimeMillis(), talker, user);
        Log.i(TAG, "tool_pat_someone ok=" + ok + " talker=" + ChatLog.shortName(talker));
        if (ok) ChatLog.info("拍一拍 -> " + ChatLog.kind(talker) + " (" + ChatLog.shortName(talker) + ") 拍了 " + ChatLog.shortName(user));
        return ok ? "已拍。" : "微信桥没连上，没拍成。";
    }

    /**
     * 第 1 层：读本地聊天历史 / 群成员。
     * 隐私边界：只能查当前会话，其他白名单会话不构成读取授权。
     */
    String runDbTool(String toolName /* 模型请求的工具名 */, String arg /* 规范化工具参数 */, String account /* 入站微信账号，禁止缓存补齐 */, String currentTalker /* 工具发起会话 */) {
        java.util.Map<String, String> a = ToolSpec.unpack(arg);
        if (a == null) return "参数格式不对。";
        String talker /* 原始会话目标 */ = a.get("talker");
        if (talker == null) talker = "";
        talker = talker.trim();
        // 模型经常不知道也不需要知道当前会话 id：给几个口语化的别名
        if (talker.isEmpty() || "here".equalsIgnoreCase(talker) || "当前".equals(talker)
                || "当前会话".equals(talker) || "me".equalsIgnoreCase(talker)) {
            talker = currentTalker == null ? "" : currentTalker;
        }
        if (talker.isEmpty()) return "不知道要查哪个会话。";
        boolean isCurrent = talker.equals(currentTalker);
        boolean allowed = isCurrent && host.readAllowed(talker);
        if (!allowed) {
            Log.i(TAG, "db_tool_denied kind=" + toolName + " talker=" + ChatLog.shortName(talker));
            return "只允许读取当前会话，或当前任务已失效。";
        }
        String keyword /* 查询关键词 */ = a.get("keyword");
        int limit /* 最多返回条数 */ = 20;
        try {
            String l = a.get("limit");
            if (l != null && !l.isEmpty()) limit = Integer.parseInt(l.trim());
        } catch (NumberFormatException ignored) {}
        if (limit < 5) limit = 5;
        if (limit > 50) limit = 50;
        String kind /* 微信数据库查询类型 */ = "room_members".equals(toolName) ? "members" : "history";
        org.json.JSONObject r /* 微信数据库返回结果 */ = host.dbQuery(kind, talker, keyword, limit);
        if (r == null) return "微信没连上或查询超时，现在查不了。";
        if (!r.optBoolean("ok", false)) {
            String err = r.optString("err", "");
            if ("not_a_group".equals(err)) return "这不是群聊，没有成员列表。";
            if ("empty_or_unknown_room".equals(err)) return "查不到这个群的成员（可能不是群，或本地没缓存）。";
            return "查询失败：" + err;
        }
        org.json.JSONArray items = r.optJSONArray("items");
        int n /* 当前候选名称 */ = items == null ? 0 : items.length();
        if (n == 0) return keyword == null || keyword.isEmpty()
                ? "没有找到聊天记录。" : "没有包含「" + keyword + "」的消息。";
        Log.i(TAG, "db_tool_ok kind=" + kind + " n=" + n);
        if ("members".equals(kind)) {
            StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder("群成员（共 " + n + " 人）:\n");
            for (int i /* 当前遍历位置 */ = 0; i < n; i++) {
                org.json.JSONObject it /* 当前素材条目 */ = items.optJSONObject(i);
                if (it == null) continue;
                sb.append(it.optString("nick", "")).append(" | ").append(it.optString("wxid", "")).append('\n');
                if (sb.length() > 3500) { sb.append("…（已截断）"); break; }
            }
            return sb.toString();
        }
        StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder("最近 " + n + " 条（新的在上）:\n");
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);
        // 群聊里不能一律写「对方」：那是三个人还是一个人，模型根本分不出来
        java.util.Map<String, String> nm /* 印象卡显示名称 */ = null;
        if (talker.endsWith("@chatroom")) {
            nm = SpeakerResolver.buildNameMap(context, talker, account);
            SpeakerResolver.fillFromRoom(talker,
                    (k, t, kw, lim) -> host.dbQuery(k, t, kw, lim), nm);
        }
        for (int i /* 当前遍历位置 */ = 0; i < n; i++) {
            org.json.JSONObject it /* 当前素材条目 */ = items.optJSONObject(i);
            if (it == null) continue;
            long ts = it.optLong("t", 0L) * 1000L;
            boolean me = it.optBoolean("me", false);
            String who /* 当前发言者显示名 */;
            if (me) {
                who = "我";
            } else if (nm != null) {
                // from = 真实发送者（群里从 content 的 "wxid:\n" 前缀解析），conv 只是会话 id。
                // 老版本回包里只有 sender/没有 from，保留 sender 兜底，避免升级瞬间全变「某人」。
                String sw = it.optString("from", "");
                if (sw.isEmpty()) sw = it.optString("sender", it.optString("wxid", ""));
                who = sw.isEmpty() ? "某人" : SpeakerResolver.display(sw, nm);
            } else {
                who = "对方";
            }
            sb.append('[').append(fmt.format(new java.util.Date(ts))).append("] ")
                    .append(who).append(": ")
                    .append(it.optString("text", "")).append('\n');
            if (sb.length() > 3500) { sb.append("…（已截断）"); break; }
        }
        return sb.toString();
    }

    /**
     * 执行 shell 类技能。
     * 只允许管理员（prefs wechat_admin 里的 wxid/会话）触发，避免被群里套话后任意执行命令。
     */
    String runSkill(String arg /* 规范化工具参数 */, String sender /* 真实发送者身份 */, String talker /* 原始会话目标 */) {
        String raw /* 外部文本或载荷原文 */ = arg == null ? "" : arg.trim();
        if (raw.isEmpty()) return "缺少技能 id。";
        String id /* 当前操作或消息关联标识 */;
        String rest = "";
        int sp = raw.indexOf(' ');
        if (sp < 0) {
            id = raw;
        } else {
            id = raw.substring(0, sp);
            rest = raw.substring(sp + 1).trim();
        }
        id = SkillStore.sanitizeId(id);
        if (id.isEmpty()) return "技能 id 不合法。";
        if (!host.sendAllowed(talker) || !isAdminCaller(sender, talker)) {
            Log.i(TAG, "skill_denied id=" + id + " sender=" + sender);
            return "当前发起人不是管理员，不能执行命令类技能。";
        }
        SkillStore.Skill sk /* 当前启用的技能 */ = SkillStore.find(context, id);
        if (sk == null) return "没有这个技能。";
        String out /* 收集后的查询结果 */ = SkillRunner.run(context, sk, rest,
                "tool=skill_run talker=" + ChatLog.shortName(talker)
                        + " sender=" + ChatLog.shortName(sender));
        Log.i(TAG, "skill_done id=" + id + " out_len=" + out.length());
        return out;
    }

    /** 管理员高权限按实际发送者 wxid 授权；不能用群 ID 代替群成员身份。 */
    boolean isAdminCaller(String sender /* 真实发送者身份 */, String talker /* 原始会话目标 */) {
        // P3：读入队时冻结的快照，不再实时查名单（防止中途改名单影响本轮）
        return host.adminSnapshot();
    }

}
