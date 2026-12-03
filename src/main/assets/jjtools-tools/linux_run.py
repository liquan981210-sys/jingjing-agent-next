# -*- coding: utf-8 -*-
"""示例插件：安全执行只读 shell 命令。

和 App 里的「shell 技能」不同，这个跑在 Linux chroot 里，
用的是 Ubuntu 的工具链，而且只放行只读命令，防止模型手滑删东西。
"""

import os
import shlex
import subprocess

TOOL = {
    "label": "Linux 只读命令",
    "name": "linux_run",
    "desc": ("在本地 Linux 里执行一条只读命令（ls / cat / df / free / ps / grep / head / tail / "
             "wc / du / find / uname / date / which / echo 等）。需要看真实文件、查进程、看磁盘时用。"
             "写操作一律拒绝，要装包请让主人手动来。"),
    "params": [
        {"name": "cmd", "desc": "要执行的命令，例如 ls -l /opt", "required": True},
    ],
}

ALLOW = (
    "ls", "cat", "head", "tail", "wc", "du", "df", "free", "ps", "grep",
    "find", "uname", "date", "which", "echo", "uptime", "id", "pwd",
    "stat", "file", "sort", "uniq", "cut", "tr",
)
# awk / sed 被移出白名单：前者 system() 能执行任意命令，后者 -i 能直接改文件
DENY_CHARS = ("|", ";", "&", "`", "$(", ">", "<", "\n", "\r")
# find 也能写：-delete 删文件、-exec/-ok 起进程
DENY_ARGS = ("-delete", "-exec", "-execdir", "-ok", "-i", "--in-place",
             "-fprint", "-fprintf", "-fls")


def handle(args):
    cmd = str(args.get("cmd") or "").strip()
    if not cmd:
        return None, "缺少 cmd 参数"
    if len(cmd) > 300:
        return None, "命令太长（上限 300 字）"
    for bad in DENY_CHARS:
        if bad in cmd:
            return None, "不允许管道、重定向或命令串联：%s" % bad

    try:
        parts = shlex.split(cmd)
    except ValueError:
        return None, "命令引号不配对"
    if not parts:
        return None, "缺少 cmd 参数"
    prog = os.path.basename(parts[0])
    if prog not in ALLOW:
        return None, "只允许只读命令，%s 不在白名单里" % prog
    for a in parts[1:]:
        if a in DENY_ARGS:
            return None, "不允许写操作参数：%s" % a

    try:
        # 必须传 list：shell=False 时传字符串会被当成程序名整体 exec，永远 FileNotFoundError
        p = subprocess.run(parts, shell=False, capture_output=True, text=True, timeout=8)
    except subprocess.TimeoutExpired:
        return None, "命令超过 8 秒，已终止"
    except Exception as e:
        return None, "执行失败：%s" % e.__class__.__name__

    out = (p.stdout or "").strip()
    err = (p.stderr or "").strip()
    if not out and not err:
        return "命令已执行（无输出）。"
    text = out if out else err
    if len(text) > 3000:
        text = text[:3000] + "\n…（已截断）"
    if p.returncode != 0 and not out:
        return None, "退出码 %d：%s" % (p.returncode, text[:200])
    return text
