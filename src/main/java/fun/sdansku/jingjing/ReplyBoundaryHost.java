package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.os.SystemClock;

/** 为单个回复绑定原始身份；所有外发和数据库读取共用即时门禁。 */
final class ReplyBoundaryHost implements ReplyEngine.Host {
    /** 实际执行传输的宿主，不对任务阶段直接暴露。 */
    private final ReplyEngine.Host delegate;
    /** 入站携带的账号，不能由新偏好或缓存替换。 */
    private final String account /* 入站微信账号，禁止缓存补齐 */;
    /** 入站携带的会话目标，工具不能另选白名单会话。 */
    private final String talker /* 原始会话目标 */;
    /** 入站真实发送者，用于约束依赖身份的操作。 */
    private final String sender /* 真实发送者身份 */;
    /** 入站单调时钟时间，所有后续副作用共享80秒期限。 */
    private final long receivedAt;
    /** 入队前冻结的管理员判定：只用真实 wxid + 管理员名单，之后不再重算。 */
    private final boolean adminSnapshot;
    /** 入队时是否允许发送，不从后续配置擅自提升预览任务。 */
    private final boolean requestedSend;
    /** 一旦失效便永久停止该任务，防止恢复配置后继续发剩余片段。 */
    private boolean denied;

    /** 构造一份不可切换账号或目标的发送边界。 */
    ReplyBoundaryHost(ReplyEngine.Host delegate /* 传输宿主 */, String account /* 原始账号 */,
                      String talker /* 原始目标 */, String sender /* 真实发送者 */,
                      long receivedAt /* 来源时刻 */, boolean requestedSend /* 入队发送权限 */) {
        this.delegate = delegate;
        this.account = account;
        this.talker = talker;
        this.sender = sender;
        this.receivedAt = receivedAt;
        this.adminSnapshot = AdminPolicy.isAdminSender(
                delegate.prefs().getString("wechat_admin", ""), account, sender, talker);
        this.requestedSend = requestedSend;
    }

    /** 判断身份、会话、最新开关和期限；任何失效都会粘性终止任务。 */
    private synchronized boolean current(String target /* 本次实际操作目标 */) {
        if (denied) return false;
        SharedPreferences preferences = delegate.prefs(); // 此刻的最新偏好
        boolean valid = ReplyBoundaryPolicy.identity(account, talker, sender)
                && talker.equals(target)
                && account.equals(preferences.getString("wechat_account", ""))
                && delegate.bridgeConnected()
                && preferences.getBoolean("wechat_enabled", false)
                && ReplyBoundaryPolicy.active(receivedAt, SystemClock.elapsedRealtime())
                && InboundWhitelist.allowHit(InboundWhitelist.allowedEntries(
                        preferences.getString("wechat_allow", "")), account, talker);
        ChatRuleStore.Rule rule = ChatRuleStore.get(preferences, talker); // 当前会话模式
        valid = valid && !"off".equals(rule.mode);
        if (!valid) {
            denied = true;
            // 诊断：定位身份失效的具体条件（只看状态，不外传内容）
            Diag.log(BridgeServer.TAG, "boundary_deny"
                    + " id=" + ReplyBoundaryPolicy.identity(account, talker, sender)
                    + " targetEq=" + talker.equals(target)
                    + " accEq=" + account.equals(preferences.getString("wechat_account", ""))
                    + " bridge=" + delegate.bridgeConnected()
                    + " enabled=" + preferences.getBoolean("wechat_enabled", false)
                    + " fresh=" + ReplyBoundaryPolicy.active(receivedAt, SystemClock.elapsedRealtime())
                    + " allow=" + InboundWhitelist.allowHit(InboundWhitelist.allowedEntries(
                            preferences.getString("wechat_allow", "")), account, talker)
                    + " mode=" + rule.mode
                    + " accLen=" + account.length() + " talkerLen=" + talker.length()
                    + " senderLen=" + sender.length()
                    + " senderIsTalker=" + sender.equals(talker));
        }
        return valid;
    }

    /** 当前会话读取只依赖身份和读取边界，不把其他白名单当成读取授权。 */
    synchronized boolean readAllowed(String target /* 待查询会话 */) {
        if (!ReplyBoundaryPolicy.identity(account, talker, sender)) {
            denied = true;
            Diag.log(BridgeServer.TAG, "read_deny identity"
                    + " accLen=" + account.length() + " talkerLen=" + talker.length()
                    + " senderLen=" + sender.length()
                    + " accAt=" + (account.indexOf('@') >= 0)
                    + " senderAt=" + (sender.indexOf('@') >= 0)
                    + " same=" + sender.equals(talker)
                    + " accHasSpace=" + (account.trim().length() != account.length()));
            return false;
        }
        if (!talker.equals(target)) return false;
        return current(target);
    }

    /** 外发还要求最新自动发送与非预览模式，拒绝后不能改走别的发送通道。 */
    synchronized boolean sendAllowed(String target /* 外发目标 */) {
        if (!current(target)) return false;
        SharedPreferences preferences = delegate.prefs(); // 在实际提交前读取最新发送开关
        ChatRuleStore.Rule rule = ChatRuleStore.get(preferences, talker); // 在实际提交前核验预览状态
        if (!requestedSend || !preferences.getBoolean("wechat_auto_send", false)
                || "preview".equals(rule.mode) || "off".equals(rule.mode)) {
            denied = true;
            return false;
        }
        return true;
    }

    /** 提交失败同样粘性停止任务，不再试另一通道或后续媒体。 */
    private synchronized boolean submitted(boolean accepted /* 底层提交结果 */) {
        if (!accepted) denied = true;
        return accepted;
    }
    /** 显式终止发生流式过滤或提交错误的任务，不允许整段回退。 */
    synchronized void deny() { denied = true; }

    /** 当前任务是否已被终止。 */
    synchronized boolean denied() { return denied; }

    /** 只透传配置读取，不隐式改变任务身份。 */
    @Override public SharedPreferences prefs() { return delegate.prefs(); }
    /** 状态信息不向微信发送。 */
    @Override public void status(String value /* 面板状态 */) { delegate.status(value); }
    /** 记录原任务说话人，拒绝改写目标。 */
    @Override public void markReply(String target /* 原始目标 */, String speaker /* 原始发言者 */) {
        if (talker.equals(target) && sender.equals(speaker)) delegate.markReply(target, speaker);
    }
    /** 每个文本首段提交前重新核验。 */
    @Override public boolean sendReply(String id /* 来源消息键 */, String text /* 正文 */) {
        return sendAllowed(talker) && submitted(delegate.sendReply(id, text));
    }
    /** 每个文本后段或占位句提交前重新核验。 */
    @Override public boolean sendSay(String id /* 片段键 */, String target /* 目标 */, String text /* 正文 */) {
        return sendAllowed(target) && submitted(delegate.sendSay(id, target, text));
    }
    /** 渲染或下载完成后的图片再次核验。 */
    @Override public boolean sendImage(String id /* 图片键 */, String target /* 目标 */,
                                       String b64 /* 图片载荷 */, boolean raw /* 原图标志 */) {
        return sendAllowed(target) && submitted(delegate.sendImage(id, target, b64, raw));
    }

    @Override public boolean sendFile(String id /* 文件键 */, String target /* 目标 */,
                                      String filename /* 文件名 */, String b64 /* 内容 */) {
        return sendAllowed(target) && submitted(delegate.sendFile(id, target, filename, b64));
    }
    /** 语音合成完成后再次核验。 */
    @Override public boolean sendVoice(String id /* 语音键 */, String target /* 目标 */,
                                       String pcm /* 音频载荷 */, int rate /* 采样率 */, int duration /* 时长 */) {
        return sendAllowed(target) && submitted(delegate.sendVoice(id, target, pcm, rate, duration));
    }
    /** 表情提交前核验，不以失败触发另一条通道。 */
    @Override public boolean sendEmoji(String id /* 表情键 */, String target /* 目标 */, String md5 /* 素材标识 */) {
        return sendAllowed(target) && submitted(delegate.sendEmoji(id, target, md5));
    }
    /** 回拍提交前核验。 */
    @Override public boolean sendPat(String id /* 拍一拍键 */, String target /* 目标 */, String user /* 被拍者 */) {
        return sendAllowed(target) && submitted(delegate.sendPat(id, target, user));
    }
    /** 主动拍人除发送边界外还必须是任务原始账号授权的发送者。 */
    @Override public boolean sendPatSync(String id /* 拍一拍键 */, String target /* 目标 */, String user /* 被拍者 */) {
        return sendAllowed(target) && admin() && submitted(delegate.sendPatSync(id, target, user));
    }
    /** 群内点名使用原目标；拒绝或超时不会改走普通文本。 */
    @Override public boolean sendAtSync(String id /* 点名键 */, String target /* 目标 */,
                                        String user /* 被点名者 */, String text /* 正文 */) {
        return sendAllowed(target) && submitted(delegate.sendAtSync(id, target, user, text));
    }
    /** 点名结果只同步给面板。 */
    @Override public void onAtResult(String target /* 目标 */, String user /* 被点名者 */,
                                     String text /* 正文 */, boolean ok /* 提交结果 */) {
        delegate.onAtResult(target, user, text, ok);
    }
    /** 任务完成通知不产生微信副作用。 */
    @Override public void onReplyFinished() { delegate.onReplyFinished(); }
    /** 能力检查也使用任务原始会话，不把账号切换后的桥当成同一连接。 */
    @Override public boolean bridgeConnected() { return readAllowed(talker); }
    /** 撤回仅可针对当前任务会话，不能扩展到其他白名单会话。 */
    @Override public boolean revokeLast(String id /* 撤回键 */, String target /* 目标 */) {
        return sendAllowed(target) && submitted(delegate.revokeLast(id, target));
    }
    /** 查询前后都验证身份；期间切账号或撤销白名单则不把结果交给模型。 */
    @Override public org.json.JSONObject dbQuery(String kind /* 查询类型 */, String target /* 目标 */,
                                                 String keyword /* 关键词 */, int limit /* 条数 */) {
        if (!readAllowed(target)) return null;
        org.json.JSONObject result = delegate.dbQuery(kind, target, keyword, limit); // 等待微信返回结果
        return readAllowed(target) ? result : null;
    }
    /** 高权限工具每次执行时绑定原任务账号和真实发送者。 */
    /** 冻结的管理员身份，供工具分级与高权限动作使用。 */
    synchronized boolean adminSnapshot() { return adminSnapshot; }

    boolean admin() {
        return readAllowed(talker) && adminSnapshot;   // P3: 用快照，不实时重查名单
    }

    boolean adminLegacy() {
        return readAllowed(talker) && AdminPolicy.isAdminSender(
                /** 读取当前任务最新配置。 */
                prefs().getString("wechat_admin", ""), account, sender, talker);
    }
}
