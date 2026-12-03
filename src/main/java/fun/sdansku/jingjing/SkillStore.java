package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地 Skills：让老师自己给鲸鲸加能力，不用改 APK。
 *
 * 两种类型：
 *  - prompt：一段预设提示，启用后注入系统提示（相当于「知识/口吻/规矩」片段）
 *  - shell ：一条命令模板，模型可以调 skill_run(id 参数) 执行，模板里的 {args} 会被替换
 *
 * 安全边界（这条必须守住）：
 *  - **shell 类默认关闭**，需要老师在设置里显式打开「允许执行命令」
 *  - 只有 enabled 的 skill 才会出现在模型可见的工具里
 *  - 命令有超时与输出上限，参数做单引号转义，模板本身只能由老师编辑
 *  - 不在白名单会话里不执行（由调用方保证）
 */
final class SkillStore {

    private static final String TAG = BridgeServer.TAG;
    private static final String FILE = "skills.json";
    static final int MAX_SKILLS = 20;
    static final int MAX_ID = 32;
    static final int MAX_NAME = 40;
    static final int MAX_DESC = 200;
    static final int MAX_BODY = 4000;

    static final String TYPE_PROMPT = "prompt";
    static final String TYPE_SHELL = "shell";
    private static final String SEED_PAT_PREF = "skill_seeded_pat_reaction_v2";

    static final class Skill {
        final String id;
        final String name;
        final String desc;
        final String type;
        final String body;
        final boolean enabled;

        Skill(String id, String name, String desc, String type, String body, boolean enabled) {
            this.id = id; this.name = name; this.desc = desc;
            this.type = type; this.body = body; this.enabled = enabled;
        }

        JSONObject toJson() {
            try {
                return new JSONObject().put("id", id).put("name", name).put("desc", desc)
                        .put("type", type).put("body", body).put("enabled", enabled);
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    private SkillStore() {}

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE);
    }

    static List<Skill> list(Context ctx) {
        ensureDefaultPatSkill(ctx);
        List<Skill> out = new ArrayList<>();
        try {
            File f = file(ctx);
            if (!f.isFile() || f.length() == 0 || f.length() > 256 * 1024) return out;
            byte[] raw = EmojiFileStore.readFileBytes(f.getAbsolutePath(), 256 * 1024);
            if (raw == null) return out;
            JSONArray arr = new JSONArray(new String(raw, "UTF-8"));
            for (int i = 0; i < arr.length() && out.size() < MAX_SKILLS; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (id.isEmpty()) continue;
                out.add(new Skill(id, o.optString("name", id), o.optString("desc", ""),
                        o.optString("type", TYPE_PROMPT), o.optString("body", ""),
                        o.optBoolean("enabled", false)));
            }
        } catch (Exception e) {
            Log.w(TAG, "skill_load_fail " + e.getClass().getSimpleName());
        }
        return out;
    }

    /** 整体覆盖保存（UI 一次提交全部）。返回是否成功。 */
    static boolean saveAll(Context ctx, JSONArray arr) {
        if (arr == null) return false;
        List<Skill> clean = new ArrayList<>();
        for (int i = 0; i < arr.length() && clean.size() < MAX_SKILLS; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String id = sanitizeId(o.optString("id", ""));
            if (id.isEmpty()) continue;
            String type = o.optString("type", TYPE_PROMPT);
            if (!TYPE_PROMPT.equals(type) && !TYPE_SHELL.equals(type)) type = TYPE_PROMPT;
            String body = o.optString("body", "");
            if (body.length() > MAX_BODY) body = body.substring(0, MAX_BODY);
            boolean enabled = o.optBoolean("enabled", false);
            // shell 类必须同时打开总开关才允许启用，避免误点
            if (TYPE_SHELL.equals(type) && enabled && !shellAllowed(ctx)) enabled = false;
            clean.add(new Skill(id, cap(o.optString("name", id), MAX_NAME),
                    cap(o.optString("desc", ""), MAX_DESC), type, body, enabled));
        }
        try {
            JSONArray out = new JSONArray();
            for (Skill s : clean) out.put(s.toJson());
            File f = file(ctx);
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(out.toString().getBytes("UTF-8"));
                fos.flush();
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "skill_save_fail " + e.getClass().getSimpleName());
            return false;
        }
    }

    static Skill find(Context ctx, String id) {
        if (id == null) return null;
        for (Skill s : list(ctx)) if (s.id.equals(id)) return s;
        return null;
    }

    static List<Skill> enabled(Context ctx) {
        List<Skill> out = new ArrayList<>();
        for (Skill s : list(ctx)) if (s.enabled) out.add(s);
        return out;
    }

    /** 允许执行 shell 的总闸，默认关。 */
    static boolean shellAllowed(Context ctx) {
        return ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                .getBoolean("wechat_skill_shell_on", false);
    }

    static void setShellAllowed(Context ctx, boolean on) {
        ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                .edit().putBoolean("wechat_skill_shell_on", on).apply();
    }

    static String sanitizeId(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < MAX_ID; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') sb.append(c);
        }
        return sb.toString();
    }

    /** 首次升级时写入默认「拍一拍情绪反应」技能；已存在则覆盖正文（保留用户的启用开关）。 */
    private static void ensureDefaultPatSkill(Context ctx) {
        if (ctx == null) return;
        android.content.SharedPreferences p = ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        if (p.getBoolean(SEED_PAT_PREF, false)) return;
        p.edit().putBoolean(SEED_PAT_PREF, true).apply();
        try {
            File f = file(ctx);
            JSONArray arr = new JSONArray();
            if (f.isFile() && f.length() > 0 && f.length() <= 256 * 1024) {
                byte[] raw = EmojiFileStore.readFileBytes(f.getAbsolutePath(), 256 * 1024);
                if (raw != null) arr = new JSONArray(new String(raw, "UTF-8"));
            }
            boolean enabled = true;
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && "pat_reaction".equals(o.optString("id"))) {
                    enabled = o.optBoolean("enabled", true);
                    found = true;
                    break;
                }
            }
            Skill sk = new Skill(
                    "pat_reaction",
                    "拍一拍情绪反应",
                    "私聊或群聊被别人拍一拍时生效：直呼对方昵称，按连拍次数演出不耐烦/反问，并配表情包；第 5 次起触发隐藏彩蛋。",
                    TYPE_PROMPT,
                    "【拍一拍反应 · 只有收到 [拍一拍] 时才用】\n"
                    + "\n"
                    + "先看清是谁拍的：入站文案形如「[拍一拍] 「稻草人」拍了拍我（对方拍了拍我）」，\n"
                    + "后面还有「[连拍状态：群聊/私聊，90秒内对方第 N 次拍你]」。\n"
                    + "回复里**必须直呼对方昵称**（例：「稻草人 你这是午睡醒了补一拍？」），不许只用一个「你」糊过去。\n"
                    + "\n"
                    + "【群聊】\n"
                    + "- 第 1 次：当众被戳，警惕或懒散地反问。例：「XX 干嘛拍我」「XX 有事说事，别在群里乱戳」\n"
                    + "- 第 2 次：点破对方（「XX 刚说完你又来」）\n"
                    + "- 第 3 次以上：进入连续剧状态，把旁观者也带进来（「排队的？一个两个都来凑」「今天这头快被拍秃了」）\n"
                    + "- 同一个人两次的说法不能重复，要有递进\n"
                    + "\n"
                    + "【私聊】\n"
                    + "- 第 1 次：傲娇应声（「干嘛呀」「手痒了？」），可以顺手 pat_back() 回拍一下\n"
                    + "- 第 2 次：不耐烦（「又拍？有话直说喵」）\n"
                    + "- 第 3～4 次：炸毛（「脑袋都要被你拍扁了」）\n"
                    + "- 第 5 次起：隐藏彩蛋，三种随机演，每次换着来：\n"
                    + "  a) 过载宕机：假装冒烟卡顿乱码，随后傲娇装死\n"
                    + "  b) 反客为主：反过来吐槽并必调 pat_back()，宣称「一次十块下品灵石」\n"
                    + "  c) 破防贴贴：嘴硬到极限突然泄气，小声同意「就准你再捏一下下」\n"
                    + "\n"
                    + "【表情包 · 重要】\n"
                    + "被拍时几乎每条都要配一张表情包，这是反应的灵魂：\n"
                    + "- 用 send_emoji(md5) 发；候选括号里是中文描述，按你这句的情绪挑最贴的\n"
                    + "- 挑不到合适的就不硬发\n"
                    + "- 表情和文字必须同一情绪：不耐烦配翻白眼/无语，躺平配生无可恋\n"
                    + "\n"
                    + "语气参考（别照抄，换着说）：\n"
                    + "「XX 你这是午睡醒了补一拍？」\n"
                    + "「刚说完就拍，你听懂人话了吗」\n"
                    + "「行吧 拍 随便拍 我躺平了」",
                    enabled
            );
            JSONArray out = new JSONArray();
            boolean replaced = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && "pat_reaction".equals(o.optString("id"))) {
                    out.put(sk.toJson());
                    replaced = true;
                } else if (o != null) {
                    out.put(o);
                }
            }
            if (!replaced) {
                if (out.length() >= MAX_SKILLS) return;
                out.put(sk.toJson());
            }
            FileOutputStream fos = new FileOutputStream(f, false);
            try {
                fos.write(out.toString(1).getBytes("UTF-8"));
                fos.flush();
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.w(TAG, "seed_pat_skill_fail " + e.getClass().getSimpleName());
        }
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}