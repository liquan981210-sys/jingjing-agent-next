package fun.sdansku.jingjing;

/** 无Android依赖的身份、期限和目标判断，供真实门禁与离线回归共用。 */
final class ReplyBoundaryPolicy {
    /** 身份必须来自当前任务，不接受self或unknown等猜测值。 */
    static boolean identity(String account /* 原始账号 */, String talker /* 原始会话 */,
                            String sender /* 原始真实发送者 */) {
        if (!known(account) || !known(talker) || !known(sender)) return false;
        return account.indexOf('@') < 0 && sender.indexOf('@') < 0
                && (talker.endsWith("@chatroom") ? !talker.equals(sender) : talker.equals(sender));
    }
    /** 外部身份字段必须非空且不是兼容占位。 */
    private static boolean known(String identity /* 待验证外部身份 */) {
        return identity != null && !identity.trim().isEmpty()
                && identity.equals(identity.trim()) && !"self".equals(identity)
                && !"unknown".equals(identity) && identity.indexOf('|') < 0
                && identity.indexOf(':') < 0 && !identity.matches(".*\\s.*");
    }
    /** 单调时钟中任务尚未超80秒且来源时间不在未来。 */
    static boolean active(long receivedAt /* 入站时刻 */, long now /* 当前单调时刻 */) {
        return receivedAt >= 0 && now >= receivedAt && now - receivedAt <= 80_000L;
    }
}
