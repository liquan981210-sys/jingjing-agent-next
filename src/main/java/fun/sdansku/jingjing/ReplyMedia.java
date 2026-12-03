package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.List;

/** 按原始任务账号读取表情与图片，构造印象卡称呼提示。 */
final class ReplyMedia {
    /** 应用环境，用于读取表情素材。 */
    final Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 带原始任务身份的宿主门禁。 */
    final ReplyBoundaryHost host /* 带身份门禁的宿主接口 */;
    /** 任务原始微信账号，禁止从当前偏好替代。 */
    final String taskAccount /* 任务绑定的原始微信账号 */;
    /** 绑定媒体处理到一个不可换目标的任务。 */
    ReplyMedia(Context context /* 应用环境，用于本地存储与素材读取 */, ReplyBoundaryHost host /* 带身份门禁的宿主接口 */, String account /* 入站微信账号，禁止缓存补齐 */) {
        this.context = context; this.host = host; this.taskAccount = account;
    }
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 优先用本地素材按图片发送，没有本地副本才走微信收藏表情通道。 */
    boolean sendEmojiWithLocal(String id /* 当前操作或消息关联标识 */, String talker /* 原始会话目标 */, String md5 /* 微信表情素材标识 */) {
        if (md5 == null || !EmojiLibrary.validMd5(md5)) return false;
        String account /* 入站微信账号，禁止缓存补齐 */ = taskAccount;
        byte[] raw /* 外部文本或载荷原文 */ = EmojiFileStore.readOriginal(context, account, md5, EmojiLibrary.MAX_SRC_BYTES);
        if (raw == null || raw.length == 0) {
            // 没有本地副本：只能走微信收藏表情通道
            return host.sendEmoji(id, talker, md5);
        }
        String b64 /* 图片Base64载荷 */ = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
        return host.sendImage(id, talker, b64, false);
    }

    /**
     * 表情候选池：已批准 md5 优先，再补表情库里**有缩略图**的条目。
     * 只读、按账号隔离；读不到就空池（空池不会发，不会编造 md5）。
     */
    /** 把候选 md5 拼成「md5（中文标签/描述）」交给模型，模型据此按情绪挑，而不是盲选。 */
    String buildEmojiHint(java.util.List<String> pool /* 本轮表情候选列表 */) {
        if (pool == null || pool.isEmpty()) return "";
        StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder();
        EmojiLibrary lib /* 按原始账号打开的表情库 */ = null;
        try {
            String account /* 入站微信账号，禁止缓存补齐 */ = taskAccount;
            lib = new EmojiLibrary(context, account);
            for (String md5 /* 微信表情素材标识 */ : pool) {
                if (sb.length() > 1000) break;
                String label /* 当前表情中文语义标签 */ = "";
                try {
                    EmojiLibrary.Item it /* 当前素材条目 */ = lib.get(md5);
                    if (it != null) {
                        label = ((it.tags == null ? "" : it.tags) + " "
                                + (it.desc == null ? "" : it.desc)).trim();
                    }
                } catch (Throwable ignored) {
                }
                if (sb.length() > 0) sb.append(';');
                sb.append(md5);
                if (!label.isEmpty()) {
                    if (label.length() > 40) label = label.substring(0, 40);
                    sb.append('（').append(label.replace(';', ' ')).append('）');
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (lib != null) try { lib.close(); } catch (Exception ignored) {}
        }
        return sb.toString();
    }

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

    /** 从人工批准与语义相关的表情里组装本轮候选池；语义池为空就返回空池，宁可这轮不发也不随机乱发。 */
    java.util.List<String> buildEmojiPool(SharedPreferences prefs /* 当前配置读取引用 */, String contextText /* 表情语义匹配上下文 */) {
        java.util.List<String> approved /* 人工批准的表情列表 */ = EmojiSendPolicy.splitApproved(
                prefs.getString("wechat_approved_emoji_md5s", ""));
        java.util.List<String> library = new java.util.ArrayList<>();
        java.util.List<String> semantic = new java.util.ArrayList<>();
        EmojiLibrary lib /* 按原始账号打开的表情库 */ = null;
        try {
            String account /* 入站微信账号，禁止缓存补齐 */ = EmojiLibrary.normalizeAccount(
                    prefs.getString("wechat_account", ""));
            lib = new EmojiLibrary(context, account);
            // 语义优先：只在「打过标」的图里按这轮的话挑，
            // 免得开心的时候抽到哭脸。没标签的库自动退回下面的随机池。
            semantic = EmojiSemantic.rank(lib.taggedWithImage(200), contextText,
                    EmojiSemantic.MAX_CANDIDATES);
            // 发送只依赖 md5（微信端有收藏即可），不要求本地有缩略图。
            // 微信收藏表情的原图在磁盘上是加密的，永远拿不到图；若死等缩略图，池子会是空的。
            library.addAll(lib.md5sForSend(24));
        } catch (Throwable ignored) {
        } finally {
            if (lib != null) try { lib.close(); } catch (Exception ignored) {}
        }
        if (!semantic.isEmpty()) {
            // 语义优先：只发「和当前上下文相关」的打标表情；人工批准过的排前面。
            java.util.Set<String> semanticSet = new java.util.HashSet<>(semantic);
            java.util.List<String> ordered = new java.util.ArrayList<>();
            for (String s0 : approved) {
                if (semanticSet.contains(s0) && !ordered.contains(s0)) ordered.add(s0);
            }
            for (String s0 : semantic) {
                if (!ordered.contains(s0)) ordered.add(s0);
            }
            java.util.List<String> merged = EmojiSendPolicy.mergePool(ordered, null);
            return merged.isEmpty() ? semantic : merged;
        }
        // 语义池为空：宁可这轮不发，也不从随机池乱发一张（要求「结合上下文」）
        return new java.util.ArrayList<>();
    }
    /**
     * 用 wxid 查真实昵称。
     * 先查通讯录缓存（好友/群聊），群成员不在缓存里，再问微信数据库的成员表。
     */
    String resolveNick(Context ctx /* 应用环境引用 */, String wxid /* 需解析称呼的成员标识 */, String talker /* 原始会话目标 */) {
        if (wxid == null || wxid.trim().isEmpty()) return "";
        String w /* 待查询成员标识 */ = wxid.trim();
        // 1) 通讯录缓存
        try {
            ContactStore.Snapshot cs /* 本地联系人快照 */ = ContactStore.load(ctx);
            if (cs != null && cs.byUser != null) {
                ContactStore.Entry e = cs.byUser.get(w);
                if (e != null && e.name != null && !e.name.trim().isEmpty()
                        && !e.name.trim().equals(w)) {
                    return clip(e.name.trim());
                }
            }
        } catch (Exception ignored) {
        }
        // 2) 群成员表（只对群聊有意义）
        if (talker != null && talker.endsWith("@chatroom")) {
            try {
                org.json.JSONObject r /* 微信数据库返回结果 */ = host.dbQuery("members", talker, "", 200);
                if (r != null && r.optBoolean("ok", false)) {
                    org.json.JSONArray arr /* 数据库返回条目集合 */ = r.optJSONArray("items");
                    if (arr == null) arr = r.optJSONArray("members");
                    if (arr != null) {
                        for (int i /* 当前遍历位置 */ = 0; i < arr.length(); i++) {
                            org.json.JSONObject o /* 当前返回条目 */ = arr.optJSONObject(i);
                            if (o == null) continue;
                            String u /* 当前返回成员身份 */ = o.optString("username", o.optString("u", "")).trim();
                            if (!w.equals(u)) continue;
                            String n /* 当前候选名称 */ = o.optString("name", o.optString("n", "")).trim();
                            if (!n.isEmpty() && !n.equals(w)) return clip(n);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    /**
     * 从群成员里找一个「名字出现在给定文本里」的人。
     * 用于模型把标题填成自己/群名时，推断它真正想评价的是谁。
     */
    String pickFromRoom(Context ctx /* 应用环境引用 */, String talker /* 原始会话目标 */, String speaker /* 来源真实发言者 */, String haystack /* 待匹配成员昵称的正文 */) {
        if (talker == null || !talker.endsWith("@chatroom") || haystack == null) return "";
        try {
            java.util.Map<String, String> map = SpeakerResolver.buildNameMap(ctx, talker, null);
            SpeakerResolver.fillFromRoom(talker, (k, t, kw, lim) -> host.dbQuery(k, t, kw, lim), map);
            String best /* 当前最可信成员名 */ = "";
            int bestLen /* 最可信成员名长度 */ = 0;
            for (java.util.Map.Entry<String, String> e : map.entrySet()) {
                String name /* 当前条目名称 */ = e.getValue();
                if (name == null || name.length() < 2) continue;
                if (e.getKey().equals(speaker)) continue;      // 不挑提问者自己
                if (!haystack.contains(name)) continue;
                if (name.length() > bestLen) {                  // 名字越长越可信
                    best = name;
                    bestLen = name.length();
                }
            }
            return best;
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 把成员昵称截到 20 字，免得称呼过长挤占整条正文。 */
    static String clip(String n /* 当前候选名称 */) {
        return n.length() > 20 ? n.substring(0, 20) : n;
    }

    /** 保留换行的安全截断，给印象卡正文用。 */
    static String trimTo(String text /* 待处理正文 */, int cap /* 输出字符上限 */) {
        if (text == null) return "";
        String t = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (t.length() <= cap) return t;
        int end = cap;
        if (Character.isHighSurrogate(t.charAt(end - 1)) && Character.isLowSurrogate(t.charAt(end))) end--;
        return t.substring(0, end);
    }

    /** 把多行正文压成单行并按字符上限截断，供日志与面板展示。 */
    static String oneLine(String text /* 待处理正文 */, int cap /* 输出字符上限 */) {
        if (text == null) return "";
        String line /* 当前待拼接文本行 */ = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (line.length() <= cap) return line;
        int end = cap;
        if (Character.isHighSurrogate(line.charAt(end - 1)) && Character.isLowSurrogate(line.charAt(end))) end--;
        return line.substring(0, end);
    }

}
