package fun.sdansku.jingjing;

import android.util.Log;


import java.util.List;

/** 执行模型选择的工具，微信副作用必须经任务宿主即时核验。 */
final class ReplyToolActions {
    /** 正在执行的回复任务。 */
    final ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */;
    /** 能力对象，记录本轮联网预算。 */
    final ReplyTools capabilities /* 本轮工具能力及预算 */;
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 按任务和工具能力创建执行器。 */
    ReplyToolActions(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */, ReplyTools capabilities /* 本轮工具能力及预算 */) { this.task = task; this.capabilities = capabilities; }
    /** 分发工具动作；所有外发均调用任务宿主门禁。 */
    String run(String toolName /* 模型请求的工具名 */, String arg /* 规范化工具参数 */) {
                    // 远程工具箱：只把参数发出去，上下文一概不出手机
                    if (ToolRegistry.isRemote(toolName)) {
                        return RemoteTools.call(task.before, toolName, arg);
                    }
                    if ("send_impression".equals(toolName)) {
                        if (!task.allowImgSend) return "当前处于预览模式，印象卡没有发送。";
                        java.util.Map<String, String> m /* 解包后的印象卡参数 */ = ToolSpec.unpack(arg);
                        String nm /* 印象卡显示名称 */ = m == null ? "" : task.media.trimTo(m.get("name"), 40);
                        String bd /* 印象卡正文 */ = m == null ? "" : task.media.trimTo(m.get("body"), 900);
                        String bf /* 印象卡摘要 */ = m == null ? "" : task.media.trimTo(m.get("brief"), 60);
                        String ft /* 印象卡页脚 */ = m == null ? "" : task.media.trimTo(m.get("footer"), 40);
                        String tr /* 印象卡性格参数 */ = m == null ? "" : task.media.trimTo(m.get("traits"), 200);
                        java.util.List<ImpressionCard.Trait> traits /* 解析后的性格特征 */ = ImpressionCard.parseTraits(tr);
                        Log.i(TAG, "impression_traits n=" + traits.size() + " raw=" + tr);
                        if (nm.isEmpty() || bd.isEmpty()) return "印象卡需要 name 和 body 两个参数。";
                        // 只在模型明显填错时才纠正，绝不无条件覆盖——
                        // 之前写成「拿提问者 wxid 查到的名字覆盖标题」，导致问谁都变成提问者本人。
                        String selfNick /* 机器人当前显示名 */ = task.host.prefs().getString("wechat_detected_nick", "");
                        java.util.Set<String> selfNames /* 当前机器人显示名集合 */ = InboundSide.collectSelfNamesStatic(task.host.prefs());
                        // 是不是填成了「鲸鲸自己」的名字
                        boolean nameIsSelf /* 候选名是否错误指向机器人 */ = (!selfNick.isEmpty() && nm.equals(selfNick))
                                || selfNames.contains(nm);
                        boolean nameIsWxid /* 候选名是否仍为身份标识 */ = nm.startsWith("wxid_") || nm.contains("@chatroom");
                        boolean nameIsGroup /* 候选名是否错误指向群名称 */ = false;
                        try {
                            ContactStore.Snapshot cs /* 本地联系人快照 */ = ContactStore.load(task.context);
                            if (cs != null && cs.byUser != null) {
                                ContactStore.Entry ge /* 当前群联系人条目 */ = cs.byUser.get(task.talker);
                                nameIsGroup = ge != null && ge.group && nm.equals(ge.name);
                            }
                        } catch (Exception ignored) {
                        }
                        if (nameIsSelf || nameIsWxid || nameIsGroup) {
                            // 明显错填时的补救顺序：
                            //   1) 群成员里找一个「名字出现在正文/原始提问里」的人
                            //   2) 都找不到，才退回提问者
                            String picked /* 正文匹配出的群成员名 */ = task.media.pickFromRoom(task.context, task.talker, task.sender,
                                    (nm + "\n" + bd + "\n" + (task.questionRef == null ? "" : task.questionRef)));
                            String realName /* 经实际成员资料解析的昵称 */ = picked.isEmpty() ? task.media.resolveNick(task.context, task.sender, task.talker) : picked;
                            if (!realName.isEmpty()) {
                                Log.i(TAG, "impression_name_fix model=" + nm + " real=" + realName
                                        + " self=" + nameIsSelf + " wxid=" + nameIsWxid
                                        + " group=" + nameIsGroup + " fromRoom=" + !picked.isEmpty());
                                nm = realName;
                            }
                        }
                        String b64 /* 图片Base64载荷 */ = ImpressionCard.renderBase64(task.context, nm, bf, bd, ft, traits);
                        if (b64 == null) return "印象卡渲染失败。";
                        task.sideEffectFired.set(true);
                        boolean ok /* 当前操作提交结果 */ = task.host.sendImage("imp_" + task.id + "_" + System.currentTimeMillis(),
                                task.talker, b64, false);
                        Log.i(TAG, "tool_impression name=" + nm.length() + " body=" + bd.length()
                                + " ok=" + ok + " b64=" + b64.length());
                        return ok ? ("已发送「" + nm + "」的印象卡。") : "印象卡已生成，但微信桥未连接。";
                    }
                    if ("send_messages".equals(toolName)) {
                        java.util.Map<String, String> m = ToolSpec.unpack(arg);
                        String raw = m == null ? null : m.get("bubbles");
                        if (raw == null && m != null) {
                            for (String k : m.keySet()) {
                                if (k.toLowerCase().contains("bubble")) { raw = m.get(k); break; }
                            }
                        }
                        if ((raw == null || raw.isEmpty()) && arg != null && !arg.isEmpty()) {
                            int eq = arg.indexOf('=');
                            raw = eq >= 0 ? arg.substring(eq + 1) : arg;
                            int tab = raw.indexOf('\t');
                            if (tab >= 0) raw = raw.substring(0, tab);
                        }
                        if (raw == null) raw = "";
                        Diag.log(TAG, "bubbles_resolve keys=" + (m == null ? "null" : m.keySet().toString())
                                + " len=" + raw.length());
                        org.json.JSONArray arr;
                        try {
                            arr = new org.json.JSONArray(raw);
                        } catch (Exception bad) {
                            // 兼容：模型可能直接给纯文本，按换行 / || / 中文分号拆
                            arr = new org.json.JSONArray();
                            String[] parts = raw.split("\\n|\\|\\||｜｜|；\\s*");
                            for (String part : parts) {
                                String t = part.trim();
                                if (!t.isEmpty()) arr.put(t);
                            }
                            if (arr.length() == 0 && !raw.trim().isEmpty()) arr.put(raw.trim());
                            Diag.log(TAG, "bubbles_loose split n=" + arr.length()
                                    + " head=" + (raw.length() > 40 ? raw.substring(0, 40) : raw));
                        }
                        int sent = 0;
                        for (int i = 0; i < arr.length() && i < 3; i++) {
                            String b = arr.optString(i, "").trim();
                            if (b.isEmpty()) continue;
                            if (b.length() > 500) b = b.substring(0, 500);
                            boolean ok = task.host.sendSay("msg_" + task.id + "_" + i, task.talker, b);
                            if (ok) sent++;
                        }
                        task.bubblesSent = sent;
                        if (sent > 0) task.sideEffectFired.set(true);
                        Log.i(TAG, "tool_send_messages n=" + sent);
                        return sent > 0 ? ("已发送 " + sent + " 条气泡。") : "发送失败。";
                    }
                    if ("no_reply".equals(toolName)) {
                        task.silent = true;
                        Log.i(TAG, "tool_no_reply");
                        return "已选择沉默，本轮不再发送。";
                    }
                    if ("send_document".equals(toolName)) {
                        java.util.Map<String, String> m = ToolSpec.unpack(arg);
                        String filename = m == null ? "" : m.get("filename");
                        String content = m == null ? "" : m.get("content");
                        if (filename == null) filename = "";
                        if (content == null) content = "";
                        if (filename.isEmpty() || content.isEmpty()) return "文件名或内容为空。";
                        String lower = filename.toLowerCase();
                        String suffix = lower.contains(".") ? lower.substring(lower.lastIndexOf('.') + 1) : "";
                        if (!java.util.Arrays.asList("txt", "md", "csv", "json", "log").contains(suffix)) {
                            return "只能发 .txt / .md / .csv / .json / .log 文件。";
                        }
                        if (filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
                            return "文件名不能包含路径分隔符或 ..";
                        }
                        byte[] raw = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        if (raw.length > 2 * 1024 * 1024) return "内容超过 2MB，先拆短一点。";
                        String b64 = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
                        boolean ok = task.host.sendFile("doc_" + task.id + "_" + System.currentTimeMillis(),
                                task.talker, filename, b64);
                        return ok ? "文档已提交发送：" + filename : "文档发送失败。";
                    }
                    if ("send_image".equals(toolName)) {
                        MediaLibrary.Item item /* 素材或查询结果条目 */ = MediaLibrary.findByIdOrTag(task.context, arg);
                        if (item == null) return "素材库未找到匹配图片。";
                        String b64 /* 图片Base64载荷 */ = MediaLibrary.readBase64(task.context, item);
                        if (b64 == null) return "图片读取失败。";
                        if (!task.allowImgSend) return "当前处于预览模式，已匹配「" + item.tag + "」但未向微信发送。";
                        task.sideEffectFired.set(true);
                        boolean ok /* 当前操作提交结果 */ = task.host.sendImage("img_" + task.id + "_" + System.currentTimeMillis(), task.talker, b64, false);
                        Log.i(TAG, "tool_send_img tag=" + item.tag + " ok=" + ok);
                        return ok ? ("已发送图片：" + item.tag) : "微信桥未连接，图片发送失败。";
                    }
                    if ("pat_back".equals(toolName)) {
                        if (!task.allowImgSend) return "当前处于预览模式，未回拍。";
                        task.sideEffectFired.set(true);
                        boolean ok /* 当前操作提交结果 */ = task.host.sendPat("pat_" + task.id + "_" + System.currentTimeMillis(), task.talker, "");
                        Log.i(TAG, "tool_pat_back ok=" + ok);
                        return ok ? "已回拍对方。" : "微信桥未连接，回拍失败。";
                    }
                    if ("send_emoji".equals(toolName)) {
                        String md5 /* 微信表情素材标识 */ = arg == null ? "" : arg.trim();
                        String approved /* 人工批准的表情列表 */ = task.host.prefs().getString("wechat_approved_emoji_md5s", "");
                        // 手动导入的表情在微信端没有收藏记录，不在 approved 里也必须允许：
                        // 判据是「已批准 ∪ 本地有原图副本」。
                        boolean localCopy /* 当前账号是否有表情原图 */ = EmojiFileStore.hasOriginal(task.context,
                                EmojiLibrary.normalizeAccount(task.account), md5);
                        if (md5.isEmpty() || (!approved.contains(md5) && !localCopy)) {
                            return "该 md5 不在已批准表情列表中。可用列表见系统提示。";
                        }
                        if (!task.allowImgSend) return "当前处于预览模式，未发送表情。";
                        task.sideEffectFired.set(true);
                        boolean ok /* 当前操作提交结果 */ = task.media.sendEmojiWithLocal("emoji_" + task.id + "_" + System.currentTimeMillis(),
                                task.talker, md5);
                        if (ok) task.emojiSentByModel.set(true);
                        Log.i(TAG, "tool_send_emoji md5=" + md5 + " ok=" + ok + " local=" + localCopy);
                        return ok ? "已发送表情包。" : "微信桥未连接，表情发送失败。";
                    }
                    if ("generate_image".equals(toolName)) {
                        if (!task.hasImgGen) return "未配置文生图接口。";
                        if (!task.allowImgSend) return "当前处于预览模式，未执行生图发送。";
                        try {
                            // 生图接口是硅基流动的，key 在 voice key 里（主密钥是 magpie 的）
                            String imgKey /* 生图调用密钥引用，不写日志 */ = "primary".equals(task.host.prefs().getString("image_gen_key_source", "voice"))
                                    ? task.config.apiKey : new ConfigVault(task.context).voiceKeyOrPrimary();
                            task.sideEffectFired.set(true); // 生图既花钱又会发出去，重跑代价最高
                            String b64 /* 图片Base64载荷 */ = ModelImage.generateImage(task.imgEp, imgKey, task.imgModel, arg);
                            boolean ok /* 当前操作提交结果 */ = task.host.sendImage("genimg_" + task.id + "_" + System.currentTimeMillis(), task.talker, b64, false);
                            Log.i(TAG, "tool_gen_img ok=" + ok + " b64=" + b64.length());
                            return ok ? "已生成图片并发送给对方。" : "图片已生成，但微信桥未连接。";
                        } catch (Exception e) {
                            Log.w(TAG, "tool_gen_img fail " + e.getClass().getSimpleName());
                            return "生图失败：" + e.getClass().getSimpleName();
                        }
                    }
                    if ("skill_run".equals(toolName)) {
                        task.sideEffectFired.set(true); // 任意 root 命令，重放可能改状态
                        return task.queries.runSkill(arg, task.sender, task.talker);
                    }
                    if ("bili_video".equals(toolName)) {
                        if (capabilities.webUsed >= ReplyTools.MAX_WEB_PER_TURN) return "本轮查询次数已用尽，请直接用已有信息回答。";
                        if (!WebTools.consume(task.host.prefs())) return "今日联网查询额度已用完，说不清也没关系。";
                        capabilities.webUsed++;
                        String out /* 收集后的查询结果 */ = BiliTools.video(arg);
                        Log.i(TAG, "tool_web kind=bili hit=" + (!out.isEmpty()) + " len=" + out.length());
                        return out.isEmpty() ? "没读到这个视频（可能不存在、已下架或被风控）。不要编造。" : out;
                    }
                    if ("web_search".equals(toolName) || "weather".equals(toolName)
                            || "web_fetch".equals(toolName)) {
                        if (capabilities.webUsed >= ReplyTools.MAX_WEB_PER_TURN) return "本轮查询次数已用尽，请直接用已有信息回答。";
                        if (!WebTools.consume(task.host.prefs())) return "今日联网查询额度已用完，说不清也没关系。";
                        capabilities.webUsed++;
                        String out /* 收集后的查询结果 */ = "weather".equals(toolName) ? WebTools.weather(arg, task.host.prefs())
                                : "web_fetch".equals(toolName) ? WebTools.fetch(arg)
                                : WebTools.search(arg);
                        Log.i(TAG, "tool_web kind=" + toolName + " hit=" + (!out.isEmpty())
                                + " len=" + out.length());
                        if (out.isEmpty()) {
                            return "没有查到（可能没网或来源不可用）。不要编造，直说没查到。";
                        }
                        return out;
                    }
                    if ("chat_history".equals(toolName) || "room_members".equals(toolName)) {
                        return task.queries.runDbTool(toolName, arg, task.account, task.talker);
                    }
                    if ("pat_someone".equals(toolName)) {
                        task.sideEffectFired.set(true);
                        return task.queries.runPatSomeone(arg, task.account, task.talker, task.id);
                    }
                    if ("at_someone".equals(toolName)) {
                        java.util.Map<String, String> aa /* 解包后的点名参数 */ = ToolSpec.unpack(arg);
                        if (aa == null) return "参数格式不对。";
                        String au /* 被点名成员标识 */ = aa.get("user"), atText = aa.get("text");
                        if (au == null || au.isEmpty() || atText == null || atText.trim().isEmpty()) return "要 @ 谁、说什么都得给我。";
                        if (atText.length() > 300) atText = atText.substring(0, 300);
                        String aTalker /* 点名操作声明的目标 */ = aa.get("talker");
                        if (aTalker == null || aTalker.trim().isEmpty() || "here".equalsIgnoreCase(aTalker.trim())) aTalker = task.talker;
                        if (!aTalker.endsWith("@chatroom")) return "@人只在群里用。";
                        boolean aCur /* 目标是否与原始会话完全相同 */ = aTalker.equals(task.talker);
                        if (!aCur) return "只允许在当前会话发送。";
                        task.sideEffectFired.set(true);
                        boolean aOk /* 点名操作实际提交结果 */ = task.host.sendAtSync("at_tool_" + System.currentTimeMillis(), aTalker, au, atText.trim());
                        task.host.onAtResult(aTalker, au, atText.trim(), aOk);
                        return aOk ? "已 @ 对方。" : "没发出去（微信拒绝或超时）。";
                    }
                    if ("revoke_last".equals(toolName)) {
                        java.util.Map<String, String> ra /* 解包后的撤回参数 */ = ToolSpec.unpack(arg == null || arg.isEmpty() ? "talker=here" : arg);
                        String rt /* 撤回操作声明的目标 */ = ra == null ? null : ra.get("talker");
                        if (rt == null || rt.trim().isEmpty() || "here".equalsIgnoreCase(rt.trim()) || "当前".equals(rt.trim())) rt = task.talker;
                        if (rt == null || rt.isEmpty()) return "不知道要撤回哪个会话的。";
                        boolean cur /* 撤回是否针对原始会话 */ = rt.equals(task.talker);
                        task.sideEffectFired.set(true);
                        boolean ok /* 当前操作提交结果 */ = cur && task.host.revokeLast("revoke_" + System.currentTimeMillis(), rt);
                        Log.i(TAG, "tool_revoke_last submitted=" + ok + " talker=" + ChatLog.shortName(rt));
                        // 插件事件 message.recall：近似实现。
                        // 微信进程里没有「收到别人撤回」的钩子，WechatHook 也拿不到 prefs，
                        // 所以这里在「主动撤回我的最后一条」真正提交成功（ok=true）时推一次，
                        // 带上 talker / type=tool / state，与 deliverRevokeLast 的语义一致。
                        if (ok) {
                            try {
                                org.json.JSONObject ev /* 插件事件载荷 */ = new org.json.JSONObject();
                                ev.put("talker", rt);
                                ev.put("type", "tool");
                                ev.put("state", "submitted");
                                RemoteTools.pushEvent(task.host.prefs(), RemoteTools.EV_MESSAGE_RECALL, ev);
                            } catch (Throwable ignored) {
                            }
                        }
                        return ok ? "已请求撤回，成不成看微信。" : "现在撤不了（会话不在白名单或微信没连上）。";
                    }
                    if ("send_file_text".equals(toolName)) {
                        String text /* 文件正文 */ = AgentFiles.plainText(task.context, arg == null ? "" : arg.trim());
                        if (text == null) return "文件不存在、过大或不是文本。";
                        if (!task.effectiveSend) return "当前不发送（预览/静音）。";
                        java.util.List<String> chunks /* 分条内容 */ = splitForSend(text, 350, 6);
                        int ok /* 成功条数 */ = 0;
                        for (int i = 0; i < chunks.size(); i++) {
                            if (task.host.sendSay("filetxt_" + task.id + "_" + i, task.talker, chunks.get(i))) ok++;
                        }
                        return ok > 0 ? ("已分 " + ok + " 条发出。") : "发送失败（微信桥未连接）。";
                    }
                    if ("fetch_file".equals(toolName)) {
                        String nm /* 目标文件名 */ = arg == null ? "" : arg.trim();
                        if (nm.isEmpty()) return "请给出文件名。";
                        org.json.JSONObject r /* 微信侧回包 */ = BridgeServer.requestFileActive(nm, 5000);
                        if (r == null) return "没取到：" + nm + "（可能还没在微信里点开下载过）。";
                        String b64 = r.optString("b64", "");
                        if (b64.isEmpty()) return "没取到：" + nm + "（未下载或超过 8MB）。";
                        String saved = AgentFiles.saveIncoming(task.context, r.optString("name", nm), b64);
                        return saved.isEmpty() ? "取到但保存失败。" : ("已取回并保存到 inbox/" + saved + "，可用 fs_read 读它。");
                    }
                    if ("fs_list".equals(toolName)) {
                        return AgentFiles.list(task.context, arg);
                    }
                    if ("fs_read".equals(toolName)) {
                        return AgentFiles.read(task.context, arg == null ? "" : arg.trim());
                    }
                    if ("fs_write".equals(toolName)) {
                        java.util.Map<String, String> m /* 解包的文件参数 */ = ToolSpec.unpack(arg);
                        String path /* 目标相对路径 */ = m == null ? "" : m.get("path");
                        String content /* 写入内容 */ = m == null ? "" : m.get("content");
                        boolean append /* 是否追加 */ = m != null && "true".equalsIgnoreCase(m.get("append"));
                        return AgentFiles.write(task.context, path, content, append);
                    }
                    if ("write_plugin".equals(toolName)) {
                        java.util.Map<String, String> m /* 解包参数 */ = ToolSpec.unpack(arg);
                        String nm /* 插件名/技能id */ = m == null ? "" : m.get("name");
                        String cd /* 源码或命令 */ = m == null ? "" : m.get("code");
                        String ty /* 类型 */ = m == null ? "" : m.get("type");
                        if ("skill".equalsIgnoreCase(ty)) {
                            return AgentFiles.writeSkill(task.context, nm, cd);
                        }
                        return AgentFiles.writePlugin(task.context, nm, cd);
                    }
                    if ("remember_fact".equals(toolName)) {
                        boolean ok /* 是否写入成功 */ = task.memoryOps.saveFact(task.memRef, task.scopeRef, arg, "对话", task.config);
                        return ok ? "记住了。" : "没记住（会话定位不到）。";
                    }
                    return task.memoryOps.runLocalLookup(task.memRef, task.scopeRef, toolName, arg);
    }

    /** 把长文本按字数分条，最多 maxChunks 条，超出部分在末条加省略标记。 */
    private static java.util.List<String> splitForSend(String text /* 正文 */, int max /* 每条字数 */, int maxChunks /* 最多几条 */) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (text == null) return out;
        int i = 0, n = text.length();
        while (i < n && out.size() < maxChunks) {
            int end = Math.min(n, i + max);
            if (end < n && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) end--;
            out.add(text.substring(i, end));
            i = end;
        }
        if (i < n && !out.isEmpty()) out.set(out.size() - 1, out.get(out.size() - 1) + "…（其余略）");
        return out;
    }

}
