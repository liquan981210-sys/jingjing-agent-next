package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Skills 的命令执行器。
 *
 * 「Ubuntu 运行环境」在这里落地成两条路，按配置二选一：
 *  1. **chroot 已有 Linux 根文件系统**（本机已有 debian chroot 时最省事，无额外安装）
 *     配置 `wechat_skill_rootfs` = 根目录，如 /data/local/tmp/eta/debian
 *     执行：su -c "chroot <rootfs> /bin/sh -lc '命令'"
 *  2. **直接用 Android 宿主 shell**（没装 Linux 时）
 *     执行：su -c "命令"
 * 两种都要求 root（su）。没有 root 就返回明确错误，不假装成功。
 *
 * 安全：
 *  - 总闸 `wechat_skill_shell_on` 默认关，关了这里一律拒绝
 *  - 命令来自老师自己编辑的模板，参数做单引号转义
 *  - 10 秒超时强杀，输出截断 2000 字
 */
final class SkillRunner {

    private static final String TAG = BridgeServer.TAG;
    private static final int TIMEOUT_SEC = 10;
    private static final int MAX_OUTPUT = 2000;

    private SkillRunner() {}

    static String rootfs(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
        String v = p.getString("wechat_skill_rootfs", "").trim();
        return v.length() > 200 ? "" : v;
    }

    static void setRootfs(Context ctx, String path) {
        String v = path == null ? "" : path.trim();
        if (v.length() > 200) v = v.substring(0, 200);
        ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                .edit().putString("wechat_skill_rootfs", v).apply();
    }

    /**
     * 执行一个 shell 类型 skill。
     * @param args 模型给的参数，可为空
     * @return 给模型看的输出（成功内容或明确错误）
     */
    static String run(Context ctx, SkillStore.Skill skill, String args) {
        return run(ctx, skill, args, "unknown");
    }

    /**
     * 同上，多带一个「谁让我跑的」用于审计。
     * @param caller 调用方标识（如 tool=skill_run talker=xxx），只进日志
     */
    static String run(Context ctx, SkillStore.Skill skill, String args, String caller) {
        if (skill == null) return "没有这个技能。";
        if (!SkillStore.TYPE_SHELL.equals(skill.type)) return "该技能不是命令类型。";
        if (!skill.enabled) return "该技能未启用。";
        if (!SkillStore.shellAllowed(ctx)) return "命令执行总开关没开，去设置里打开。";
        String template = skill.body == null ? "" : skill.body.trim();
        if (template.isEmpty()) return "这个技能没有配置命令。";

        String rf = rootfs(ctx);
        String finalCmd = buildCommand(template, args, rf);

        // 审计：root 命令落地前先留痕（改执行逻辑的事不做，只多一行日志）。
        // 只记模板本身（{args} 保持占位），参数是模型给的、可能带敏感信息，
        // 只记长度不记内容；输出也截断 200 字。
        ChatLog.warn("skill_exec id=" + skill.id
                + " name=" + trimName(skill.name)
                + " caller=" + (caller == null || caller.isEmpty() ? "unknown" : caller)
                + " " + auditSummary(template, rf)
                + " argChars=" + (args == null ? 0 : args.trim().length()));

        Process proc = null;
        try {
            proc = Runtime.getRuntime().exec(new String[]{"su", "-c", finalCmd});
            final Process p = proc;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                InputStream in = null;
                try {
                    in = p.getInputStream();
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        if (buf.size() > MAX_OUTPUT * 4) break;
                        buf.write(b, 0, n);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                }
            }, "skill-exec-out");
            reader.setDaemon(true);
            reader.start();

            boolean done = proc.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!done) {
                proc.destroyForcibly();
                Log.i(TAG, "skill_timeout id=" + skill.id);
                return "命令超过 " + TIMEOUT_SEC + " 秒，已终止。";
            }
            try { reader.join(800); } catch (InterruptedException ignored) {}
            String out = buf.toString("UTF-8").trim();
            int code = proc.exitValue();
            Log.i(TAG, "skill_run id=" + skill.id + " exit=" + code + " out=" + out.length());
            if (out.isEmpty()) {
                return code == 0 ? "命令已执行（无输出）。" : "命令失败（退出码 " + code + "，无输出）。";
            }
            return out.length() > MAX_OUTPUT ? out.substring(0, MAX_OUTPUT) + "…（已截断）" : out;
        } catch (Exception e) {
            Log.w(TAG, "skill_run_fail id=" + skill.id + " " + e.getClass().getSimpleName());
            return "命令执行失败：" + e.getClass().getSimpleName()
                    + "（没有 root 或命令不可用）";
        } finally {
            if (proc != null) try { proc.destroy(); } catch (Exception ignored) {}
        }
    }

    /**
     * 构造最终命令（纯函数，便于单测）。
     *
     * 参数**不拼进命令串**，而是放进环境变量 SKILL_ARGS，模板里的 {args} 换成 "$SKILL_ARGS"。
     * 这样即使模板写成 sh -c "{args}"，参数也不会被再解释一次（原先拼单引号防不住这种模板）。
     */
    static String buildCommand(String template, String args, String rootfs) {
        String arg = args == null ? "" : args.trim();
        String cmd = template.replace("{args}", "\"$SKILL_ARGS\"");
        if (rootfs != null && !rootfs.isEmpty()) {
            return "SKILL_ARGS=" + escapeSingle(arg)
                    + " chroot " + escapeSingle(rootfs) + " /bin/sh -lc " + escapeSingle(cmd);
        }
        return "SKILL_ARGS=" + escapeSingle(arg) + "; " + cmd;
    }

    /** 审计用的命令摘要：参数一律不记内容，压平换行后截断到 200 字。 */
    static String auditSummary(String template, String rootfs) {
        String s = template == null ? "" : template;
        s = s.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.length() > 200) s = s.substring(0, 200) + "…";
        return (rootfs != null && !rootfs.isEmpty() ? "chroot=" + rootfs + " " : "") + "cmd=" + s;
    }

    private static String trimName(String name) {
        if (name == null) return "";
        String s = name.replace('\r', ' ').replace('\n', ' ').trim();
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** 单引号转义，避免参数把命令拼穿。 */
    static String escapeSingle(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }
}