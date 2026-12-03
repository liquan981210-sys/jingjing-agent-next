package fun.sdansku.jingjing;

/** 管理员授权只绑定本轮真实微信账号和真实请求者，不接受旧裸名单。 */
final class AdminPolicy {
    /** 工具类不创建实例。 */
    private AdminPolicy() {}

    /**
     * 校验本轮管理员身份；名单条目只允许“账号|真实发送者”。
     * @param raw 管理员配置原文，条目以空白、逗号或分号分隔
     * @param account 本轮消息的真实登录账号，不接受 self 占位
     * @param sender 本轮消息的真实发送者，不允许机器人自身冒充请求者
     * @param talker 本轮私聊联系人或群标识；私聊必须等于发送者
     * @return 配置中同时精确匹配账号与发送者时才授权
     */
    static boolean isAdminSender(String raw, String account, String sender, String talker) {
        if (raw == null || raw.trim().isEmpty()) return false;
        if (!realUser(account) || !realUser(sender)) return false;
        if (talker == null || talker.isEmpty() || !talker.equals(talker.trim())) return false;
        if (sender.equals(account)) return false;
        // 群 ID 只表达范围；群内同一合法管理员在不同群保持同账号授权。
        if (!talker.endsWith("@chatroom") && !sender.equals(talker)) return false;
        // 本轮账号和发送者组成唯一授权条目，不拆分或升级旧裸名单。
        String expected = account + "|" + sender;
        // 逐条比较配置；不缓存结果，使撤权在下一次判定立即生效。
        for (String entry : raw.trim().split("[\\s,，;；]+")) {
            if (expected.equals(entry)) return true;
        }
        return false;
    }

    /**
     * 校验外部传入的个人微信标识，拒绝占位、群标识和复合格式。
     * @param value 来自消息身份的账号或真实发送者
     * @return 是否为可用于授权比较的个人标识
     */
    private static boolean realUser(String value) {
        // value 是微信账号或真实发送者，不接受空白归一后猜测身份。
        return value != null && !value.isEmpty() && value.equals(value.trim())
                && !"self".equals(value) && !"unknown".equals(value)
                && !value.contains("@") && !value.contains("|")
                && !value.contains(":") && !value.matches(".*\\s.*");
    }
}
