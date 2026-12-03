package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 鲸鲸的本地文件工作区：别人发来的文件落盘、模型读写改文件、以及把模型写的 Python 插件部署到工具箱。
 *
 * 安全边界：文件读写一律限制在 App 私有 {@code files/agent_ws/} 内，拒绝绝对路径与 ".."；
 * 只当文本处理（含 NUL 的二进制拒绝）。写插件需要 root，走 su 复制到 chroot 工具箱并重启。
 */
final class AgentFiles {
    /** 文本文件读写上限 500KB，防模型把内存拖爆。 */
    private static final int MAX_TEXT = 500 * 1024;
    /** 入站文件落盘上限 8MB（base64 过桥别太大）。 */
    private static final int MAX_INCOMING = 8 * 1024 * 1024;

    private AgentFiles() {}

    /** 工作区根目录：files/agent_ws。 */
    private static File root(Context c /* 应用环境 */) {
        File d = new File(c.getApplicationContext().getFilesDir(), "agent_ws");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /** 入站文件目录：files/agent_ws/inbox。 */
    private static File inbox(Context c /* 应用环境 */) {
        File d = new File(root(c), "inbox");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /** 保存别人发来的文件（base64）到 inbox，返回落盘文件名；失败返回空串。 */
    static String saveIncoming(Context c, String name /* 原始文件名 */, String b64 /* 文件字节的 base64 */) {
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            if (raw.length == 0 || raw.length > MAX_INCOMING) return "";
            String safe = safeName(name);
            if (safe.isEmpty()) safe = "file";
            String fn = System.currentTimeMillis() + "_" + safe;
            File f = new File(inbox(c), fn);
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(raw); }
            return fn;
        } catch (Exception e) {
            return "";
        }
    }

    /** 列目录（单层），返回「名字 大小B」每行一条。 */
    static String list(Context c, String dirRel /* 相对路径，空=根 */) {
        File dir = resolve(c, dirRel == null || dirRel.trim().isEmpty() ? "" : dirRel.trim());
        if (dir == null || !dir.isDirectory()) return "目录不存在：" + dirRel;
        File[] fs = dir.listFiles();
        if (fs == null || fs.length == 0) return "（空目录）";
        StringBuilder sb = new StringBuilder();
        for (File f : fs) {
            if (f.isFile()) sb.append(f.getName()).append("  ").append(f.length()).append("B\n");
            else sb.append(f.getName()).append("/\n");
        }
        String s = sb.toString();
        return s.length() > 4000 ? s.substring(0, 4000) : s;
    }

    /** 读文本文件（拒绝二进制、限长）。 */
    static String read(Context c, String path /* 相对路径 */) {
        File f = resolve(c, path);
        if (f == null || !f.isFile()) return "文件不存在：" + path;
        if (f.length() > MAX_TEXT) return "文件太大（>" + (MAX_TEXT / 1024) + "KB），读不了文本。";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] raw = readAll(in);
            for (byte b : raw) if (b == 0) return "这是二进制文件，不按文本读。";
            String s = new String(raw, StandardCharsets.UTF_8);
            return s.length() > 20000 ? s.substring(0, 20000) : s;
        } catch (Exception e) {
            return "读取失败：" + e.getClass().getSimpleName();
        }
    }

    /** 写文本文件（覆盖或追加），父目录自动创建。 */
    static String write(Context c, String path /* 相对路径 */, String content /* 内容 */, boolean append /* 是否追加 */) {
        File f = resolve(c, path);
        if (f == null) return "路径不合法（只能是 agent_ws 内的相对路径，不能含 .. 或绝对路径）。";
        if (content == null) content = "";
        if (content.length() > MAX_TEXT) return "内容太大（>" + (MAX_TEXT / 1024) + "KB）。";
        try {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory()) p.mkdirs();
            try (FileOutputStream o = new FileOutputStream(f, append)) {
                o.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return "已写入 " + path + "（" + content.length() + " 字" + (append ? "，追加" : "") + "）";
        } catch (Exception e) {
            return "写入失败：" + e.getClass().getSimpleName();
        }
    }

    /** 把一条 shell 命令写成技能（SkillStore，type=shell）。 */
    static String writeSkill(Context c /* 应用环境 */, String id /* 技能 id */, String command /* shell 命令 */) {
        String sid = SkillStore.sanitizeId(id);
        if (sid.isEmpty()) return "技能 id 不合法（字母数字下划线）。";
        String body = command == null ? "" : command.trim();
        if (body.isEmpty()) return "技能命令为空。";
        try {
            java.util.List<SkillStore.Skill> cur = SkillStore.list(c);
            org.json.JSONArray arr = new org.json.JSONArray();
            boolean replaced = false;
            for (SkillStore.Skill s : cur) {
                if (s.id.equals(sid)) {
                    arr.put(new SkillStore.Skill(sid, s.name, "模型写入", SkillStore.TYPE_SHELL, body, true).toJson());
                    replaced = true;
                } else {
                    arr.put(s.toJson());
                }
            }
            if (!replaced) {
                if (cur.size() >= SkillStore.MAX_SKILLS) return "技能已达上限 " + SkillStore.MAX_SKILLS + " 条。";
                arr.put(new SkillStore.Skill(sid, sid, "模型写入", SkillStore.TYPE_SHELL, body, true).toJson());
            }
            return SkillStore.saveAll(c, arr) ? ("技能已写入：" + sid) : "技能写入失败（id 非法或超限）。";
        } catch (Exception e) {
            return "写技能异常：" + e.getClass().getSimpleName();
        }
    }

    /** 把模型写的 Python 插件写到工具箱 tools 目录并重启工具箱（需 root）。 */
    static String writePlugin(Context c, String name /* 插件文件名 */, String code /* Python 源码 */) {
        String n = safePlugin(name);
        if (n.isEmpty()) return "插件名不合法（只允许字母数字下划线，可省 .py）。";
        if (code == null || code.trim().isEmpty()) return "插件代码为空。";
        if (code.length() > 20000) return "插件代码太大（>20000 字）。";
        try {
            File tmp = new File(c.getCacheDir(), n);
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(code.getBytes(StandardCharsets.UTF_8)); }
            String rootfs = c.getSharedPreferences("agent_config", Context.MODE_PRIVATE)
                    .getString("wechat_skill_rootfs", "/data/local/linux/chroot-linux-ubuntu");
            String tools = rootfs + "/opt/jjtools/tools";
            String cmd = "cp '" + tmp.getAbsolutePath() + "' '" + tools + "/" + n + "'; "
                    + "chmod 644 '" + tools + "/" + n + "'; "
                    + "if chroot '" + rootfs + "' /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin python3 -m py_compile /opt/jjtools/tools/" + n + "; then "
                    + "echo OK; "
                    + "else rm -f '" + tools + "/" + n + "'; exit 3; fi";
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            int rc = p.waitFor();
            if (rc == 3) return "写插件失败：Python 语法错误，已回滚（插件未部署）。请修正代码再试。";
            return rc == 0 ? ("插件已写入 " + n + "（已过语法自检，工具箱会按目录变更自动热加载）")
                    : ("写插件失败 rc=" + rc + "，检查 Root 或工具箱是否部署。");
        } catch (Exception e) {
            return "写插件异常：" + e.getClass().getSimpleName();
        }
    }

    /** 取纯文本内容（失败/二进制/过大返回 null），供 send_file_text 分条发送。 */
    static String plainText(Context c, String path /* 相对路径 */) {
        File f = resolve(c, path);
        if (f == null || !f.isFile() || f.length() > MAX_TEXT) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] raw = readAll(in);
            for (byte b : raw) if (b == 0) return null;
            return new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** 相对路径 → 安全 File；越界/绝对/含 .. 返回 null。 */
    private static File resolve(Context c, String rel /* 相对路径 */) {
        if (rel == null) return null;
        String r = rel.replace('\\', '/').trim();
        if (r.startsWith("/") || r.contains("..")) return null;
        File base = root(c);
        File f = new File(base, r);
        try {
            String bp = base.getCanonicalPath();
            String fp = f.getCanonicalPath();
            if (!fp.equals(bp) && !fp.startsWith(bp + File.separator)) return null;
        } catch (IOException e) {
            return null;
        }
        return f;
    }

    /** 读满整个文件。 */
    private static byte[] readAll(FileInputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** 文件名消毒：去掉路径分隔等非法字符。 */
    private static String safeName(String name /* 原文件名 */) {
        if (name == null) return "";
        return name.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").trim();
    }

    /** 插件文件名消毒：只允许 [A-Za-z0-9_]，自动补 .py。 */
    private static String safePlugin(String name /* 插件名 */) {
        if (name == null) return "";
        String n = name.trim();
        if (!n.endsWith(".py")) n = n + ".py";
        return n.matches("[A-Za-z0-9_]+\\.py") ? n : "";
    }
}
