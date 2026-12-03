package fun.sdansku.jingjing;



import java.util.List;

/** 声明当前任务可见的工具能力并维护联网预算。 */
final class ReplyTools implements ModelClient.ToolContext {
    /** 当前任务，只提供其权限范围内的能力。 */
    final ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */;
    /** 本轮联网工具已用次数。 */
    int webUsed /* 本轮已用联网次数 */;
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 每轮联网查询上限。 */
    static final int MAX_WEB_PER_TURN = 2;
    /** 绑定工具能力到任务。 */
    ReplyTools(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */) { this.task = task; }

    /** 记录本轮真正发出去的 user 内容，落库时用它保证下一轮前缀一致。 */
    @Override public void onUserPayload(String payload /* 发送版 user 内容 */) { task.sentUser = payload; }

    /** 冻结的管理员身份，来自入队时的快照。 */
    @Override public boolean isAdmin() { return task.host.adminSnapshot(); }
                @Override public String mediaTags() { return task.tagsHint; }
                @Override public boolean canPatBack() {
                    return task.questionRef.startsWith("[拍一拍]") && task.allowImgSend;
                }
                /** 提供本轮允许的表情候选。 */
                @Override public String emojiMd5s() {
                    // 只有掷中且真能发（非预览、池子非空）时，才让模型看到这个工具
                    return task.emojiHit ? task.emojiHint : "";
                }
                /** 判断本轮是否配置生图接口。 */
                @Override public boolean canGenerateImage() { return task.hasImgGen; }
                @Override public String skillsPrompt() {
                    java.util.List<SkillStore.Skill> all /* 所有启用技能 */ = SkillStore.enabled(task.context);
                    StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder();
                    for (SkillStore.Skill sk /* 当前启用的技能 */ : all) {
                        if (!SkillStore.TYPE_PROMPT.equals(sk.type)) continue;
                        if (sb.length() > 3600) break;
                        sb.append("- ").append(sk.name).append("：\n").append(sk.body).append('\n');
                    }
                    return sb.toString();
                }
                /** 收集已授权命令技能标识。 */
                @Override public String skillIds() {
                    if (!SkillStore.shellAllowed(task.context)) return "";
                    StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder();
                    for (SkillStore.Skill sk /* 当前启用的技能 */ : SkillStore.enabled(task.context)) {
                        if (!SkillStore.TYPE_SHELL.equals(sk.type)) continue;
                        if (sb.length() > 0) sb.append(',');
                        sb.append(sk.id);
                    }
                    return sb.toString();
                }

                /** 判断本轮联网预算和总开关。 */
                @Override public boolean canLookOutside() {
                    try {
                        if (!WebTools.enabled(task.host.prefs())) return false;
                        if (webUsed >= MAX_WEB_PER_TURN) return false;
                        int left /* 本日剩余联网次数 */ = WebTools.remainingToday(task.host.prefs());
                        return left != 0;
                    } catch (RuntimeException e) {
                        return false;
                    }
                }
                /** 读取当前工具开关。 */
                @Override public boolean toolSwitch(String toolName /* 模型请求的工具名 */) {
                    return ToolRegistry.switchOn(task.host.prefs(), toolName);
                }
                /** 复用本轮联网读取许可。 */
                @Override public boolean canFetchWeb() { return canLookOutside(); }
                @Override public boolean canRemoteTools() {
                    return RemoteTools.configured(task.before);
                }
                /** 绑定原始请求者检查拍人权限。 */
                @Override public boolean canPatSomeone() { return task.allowImgSend && task.queries.isAdminCaller(task.sender, task.talker); }
                @Override public boolean canAt() { return task.allowImgSend && task.host.bridgeConnected() && task.talker.endsWith("@chatroom"); }
                /** 检查当前会话撤回能力。 */
                @Override public boolean canRevoke() { return task.host.bridgeConnected(); }
                @Override public boolean canReadHistory() { return task.host.bridgeConnected(); }
                /** 返回任务原始会话目标。 */
                @Override public String currentTalker() { return task.talker; }
                @Override public boolean onSlowTool(String toolName /* 模型请求的工具名 */) {
                    // 只有真能发消息、且这一轮还没说过时才占位，避免预览模式乱发
                    if (!task.allowImgSend) return false;
                    if (!task.said.compareAndSet(false, true)) return false;
                    return task.stream.placeholder("tool:" + toolName);
                }
    /** 执行模型工具时仍核验任务身份，而非仅依赖schema生成时状态。 */
    @Override public String run(String toolName /* 模型请求的工具名 */, String arg /* 规范化工具参数 */) {
        if (!task.host.readAllowed(task.talker)) return "任务身份或会话权限已失效。";
        String out = new ReplyToolActions(task, this).run(toolName, arg);
        try {
            String brief = out == null ? "null" : out;
            if (brief.length() > 60) brief = brief.substring(0, 60) + "…";
            Diag.log(TAG, "tool_run name=" + toolName + " argLen=" + (arg == null ? 0 : arg.length())
                    + " out=" + brief.replace('\n', ' '));
        } catch (Throwable ignored) {
        }
        return out;
    }

}
