package fun.sdansku.jingjing;

/** 统一清理完整回复和插件改写结果，不承担发送职责。 */
final class ReplyOutputPolicy {
    /** 选择插件非空改写；空改写表示沿用原回复。 */
    static String choose(String original /* 原始回复 */, String override /* 插件返回正文 */) {
        return override == null || override.trim().isEmpty() ? original : override;
    }

    /** 清理内部标记，返回实际可见正文。 */
    static String clean(String content /* 待校验正文 */) {
        return OutboundClean.clean(content);
    }

    /** 给出正文被拒绝的原因，空串表示允许进入发送门禁。 */
    static String reject(String content /* 已清洗正文 */, String words /* 当前屏蔽词配置 */) {
        if (content.isEmpty()) return "empty";
        if (content.length() > 2000) return "too_long";
        return SafetyFilter.hit(SafetyFilter.words(words), content) == null ? "" : "blocked";
    }
}
