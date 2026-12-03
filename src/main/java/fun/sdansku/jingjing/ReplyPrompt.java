package fun.sdansku.jingjing;




/** 组织群场景和拍一拍称呼提示，不读取其他会话正文。 */
final class ReplyPrompt {
    /** 把拍一拍文案里的 ${wxid_xxx} 换成群昵称（自己则标「我」）。 */
    static String replacePatWxid(String text /* 待处理正文 */, java.util.Map<String, String> nameMap /* 真实成员标识到显示名映射 */,
                                         java.util.Set<String> selfNames /* 当前机器人显示名集合 */, String selfWxid /* 当前任务机器人微信身份 */) {
        if (text == null || nameMap == null) return text;
        java.util.regex.Matcher m /* 解包后的印象卡参数 */ = java.util.regex.Pattern
                .compile("\\$\\{(wxid_[A-Za-z0-9_-]{3,64})\\}").matcher(text);
        StringBuffer sb /* 待组装文本缓冲 */ = new StringBuffer();
        while (m.find()) {
            String wxid /* 需解析称呼的成员标识 */ = m.group(1);
            String who /* 当前发言者显示名 */ = SpeakerResolver.display(wxid, nameMap);
            if (selfNames != null && selfNames.contains(who)) who = "我";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(who));
        }
        m.appendTail(sb);
        return sb.toString();
    }
    /**
     * 场景提示：告诉模型「现在该多长、该用什么语气」。
     *
     * 这两点是从 MaiBot / AstrBot 身上学到的——它们的回复之所以"像人"，
     * 一半靠人格，另一半靠**先判断这一轮该说什么类型**，而不是一律有问必答。
     * 这里用规则判断，不额外调用模型（手机上每次多一次请求代价太大）。
     */
    static String sceneHint(String talker /* 原始会话目标 */, String input /* 注入知识和记忆后的模型输入 */) {
        boolean group = talker != null && talker.endsWith("@chatroom");
        String t = input == null ? "" : input.trim();
        String intent;
        if (t.contains("？") || t.contains("?") || t.contains("怎么") || t.contains("为什么")
                || t.contains("为啥") || t.contains("帮")) {
            intent = "先直接回答对方的问题，再补一句自己的看法，别绕";
        } else if (t.matches(".*(累|烦|难受|生气|气死|哭|压力|emo|崩溃|不想).*")) {
            intent = "先接住情绪（共情），不要讲道理、不要给方案";
        } else if (t.length() <= 4) {
            intent = "像真人随口接一句，别展开、别总结";
        } else if (t.contains("@")) {
            intent = "回应被点到的内容，别把整段复述一遍";
        } else {
            intent = "顺着对方的话往下说，别总结、别列点";
        }
        String len = group
                ? "群聊里就用一句话（30 字以内），不要 markdown、不要列表、不要括号动作"
                : "私聊可以说 1~3 句（80 字以内），不要 markdown、不要列表";
        return "[场景提示] " + len + "；" + intent + "。";
    }

}
