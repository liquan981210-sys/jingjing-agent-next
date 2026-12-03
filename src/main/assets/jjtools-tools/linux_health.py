# -*- coding: utf-8 -*-
"""示例插件：Linux 环境体检。

放在 /opt/jjtools/tools/ 下，服务会自动发现它（改完不用重启，10 秒内生效）。

最小接口就两样：
  TOOL   —— 给模型看的名字/说明/参数
  handle —— 真正干活，收到 dict，返回字符串或 (文本, 错误)
"""

import os
import platform
import shutil
import subprocess

TOOL = {
    "label": "Linux 体检",
    "name": "linux_health",
    "desc": "查当前 Linux 环境：发行版、内核、内存、磁盘、已装的关键工具。主人问 Linux 状态、环境怎么样、还剩多少空间时用。",
    "params": [
        {"name": "detail", "desc": "填 1 时额外列出已安装的开发工具", "required": False},
    ],
}


def _run(cmd):
    try:
        p = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=8)
        return (p.stdout or p.stderr or "").strip()
    except Exception:
        return ""


def handle(args):
    lines = []
    try:
        with open("/etc/os-release", encoding="utf-8") as f:
            for line in f:
                if line.startswith("PRETTY_NAME="):
                    lines.append("系统：" + line.split("=", 1)[1].strip().strip('"'))
                    break
    except OSError:
        lines.append("系统：未知")

    lines.append("架构：" + platform.machine())
    lines.append("内核：" + platform.release())

    try:
        with open("/proc/meminfo", encoding="utf-8") as f:
            info = dict(l.split(":", 1) for l in f if ":" in l)
        total = int(info.get("MemTotal", "0 kB").split()[0]) // 1024
        avail = int(info.get("MemAvailable", "0 kB").split()[0]) // 1024
        lines.append("内存：可用 %d MB / 共 %d MB" % (avail, total))
    except (OSError, ValueError):
        pass

    try:
        du = shutil.disk_usage("/")
        lines.append("磁盘：可用 %.1f GB / 共 %.1f GB"
                     % (du.free / 1073741824.0, du.total / 1073741824.0))
    except OSError:
        pass

    if str(args.get("detail") or "").strip() == "1":
        have, miss = [], []
        for name in ("python3", "git", "curl", "gcc", "node", "sqlite3", "rg", "jq"):
            (have if shutil.which(name) else miss).append(name)
        lines.append("已装：" + ("、".join(have) if have else "无"))
        lines.append("未装：" + ("、".join(miss) if miss else "无"))

    up = _run("uptime")
    if up:
        lines.append("负载：" + up.split("load average:", 1)[-1].strip())

    return "\n".join(lines)
