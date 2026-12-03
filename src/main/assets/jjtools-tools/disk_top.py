# -*- coding: utf-8 -*-
"""示例插件：磁盘与目录占用排行（协议 v2 新格式示范）。

旧写法只导出 TOOL + handle；这里在旧写法之上再加一个 PLUGIN 描述块，
服务端据此生成设置页（config）、事件订阅（events）与命令入口（commands）。
模块级 TOOL 仍然保留，所以旧版服务端把它当 v1 插件也能照常跑。

协议细节见 docs/PLUGIN-PROTOCOL-v2.md；放到 /opt/jjtools/tools/ 下即被自动发现
（改完不用重启，10 秒内生效）。

行为说明：
  * 列出 path 下最占空间的子目录，并在首行显示该分区的可用/总容量。
  * depth = 扫描深度（递归层数），默认取配置值 2；depth=0 表示不限深度，
    与 v1 的全量递归行为完全一致。
  * top_n = 显示条数，默认取配置值 10。
  * 工具调用的 args 里显式给了 depth/top_n 时优先用 args，留空用配置值。
"""

import os
import shutil

TOOL = {
    "label": "目录占用",
    "name": "disk_top",
    "desc": "看 Linux 里哪些目录最占空间（默认 /opt /var /usr /root /tmp）。主人问空间去哪了、哪个目录大时用。",
    "params": [
        {"name": "path", "desc": "要统计的目录，默认 /", "required": False},
        {
            "name": "depth",
            "desc": "扫描深度（递归层数）；留空用配置默认值，填 0 表示不限深度",
            "required": False,
        },
        {
            "name": "top_n",
            "desc": "显示条数；留空用配置默认值",
            "required": False,
        },
    ],
}

_DEFAULTS = {"depth": 2, "top_n": 10}

# 当前生效的配置；configure() 会把服务端下发的配置合并进来。
_CFG = {"depth": 2, "top_n": 10}

PLUGIN = {
    "id": "disk_top",
    "label": "目录占用",
    "version": "2.0.0",
    "requires": {"jjtools": ">=2.0.0"},
    "permissions": ["exec"],
    "config": [
        {"key": "depth", "type": "int", "default": 2, "label": "扫描深度"},
        {"key": "top_n", "type": "int", "default": 10, "label": "显示条数"},
    ],
    "tools": [TOOL],
}

_MAX_FILES = 20000


def configure(cfg):
    """加载时与配置变更（POST /config）后由服务端调用。

    cfg 是 config 默认值与当前已保存值浅合并后的 dict；这里把它落到 _CFG，
    非法值回退到默认值。返回值会被忽略（这里返回合并结果方便自测）。
    """
    if not isinstance(cfg, dict):
        cfg = {}
    for key, dflt in _DEFAULTS.items():
        value = cfg.get(key, dflt)
        try:
            _CFG[key] = int(value)
        except (TypeError, ValueError):
            _CFG[key] = dflt
    if _CFG["depth"] < 0:
        _CFG["depth"] = 0
    if _CFG["top_n"] < 1:
        _CFG["top_n"] = 1
    return dict(_CFG)


def _pick_int(value, fallback, minimum):
    """args 没显式给（None 或空串）就用 fallback，其它情况做一次宽松转换。"""
    if value is None or (isinstance(value, str) and not value.strip()):
        value = fallback
    try:
        num = int(str(value).strip())
    except (TypeError, ValueError):
        num = int(fallback)
    return num if num >= minimum else minimum


def _du(path, max_depth=0):
    """返回 [(字节数, 目录全路径), ...]，按体积从大到小。

    max_depth <= 0 表示不限深度（v1 行为）；否则只累加 path 下 max_depth 层内的文件。
    """
    out = []
    try:
        names = os.listdir(path)
    except OSError:
        return []
    base = len(path.rstrip("/").split("/")) - 1
    for name in names:
        full = os.path.join(path, name)
        if not os.path.isdir(full) or os.path.islink(full):
            continue
        total = 0
        seen = 0
        try:
            for root, dirs, files in os.walk(full):
                for f in files:
                    try:
                        total += os.path.getsize(os.path.join(root, f))
                    except OSError:
                        pass
                    seen += 1
                if max_depth > 0:
                    level = len(root.rstrip("/").split("/")) - 1 - base
                    if level >= max_depth:
                        dirs[:] = []
                if seen > _MAX_FILES:
                    break
        except OSError:
            continue
        out.append((total, full))
    out.sort(reverse=True)
    return out


def handle(args):
    if not isinstance(args, dict):
        args = {}
    path = str(args.get("path") or "/").strip() or "/"
    if not path.startswith("/"):
        path = "/" + path
    if not os.path.isdir(path):
        return None, "目录不存在：%s" % path

    depth = _pick_int(args.get("depth"), _CFG.get("depth", 2), 0)
    top_n = _pick_int(args.get("top_n"), _CFG.get("top_n", 10), 1)

    try:
        du = shutil.disk_usage(path)
        head = "总计：可用 %.1f GB / 共 %.1f GB" % (
            du.free / 1073741824.0, du.total / 1073741824.0)
    except OSError:
        head = ""

    rows = _du(path, depth)[:top_n]
    if not rows:
        return head or "这个目录下没有子目录。", None

    lines = [head] if head else []
    for size, full in rows:
        lines.append("%8.1f MB  %s" % (size / 1048576.0, full))
    return "\n".join(lines)