# -*- coding: utf-8 -*-
"""示例插件：B 站热门榜（演示插件里发网络请求）。

接口只有两件事：TOOL 描述自己，handle 干活。
"""

import json
import urllib.request

TOOL = {
    "label": "B站热榜",
    "name": "bili_hot",
    "desc": "取 B 站热门视频榜（前 N 条标题与播放量）。主人问 B 站热榜、最近什么视频火、推荐视频时用。",
    "params": [
        {"name": "limit", "desc": "取几条，1-20，默认 10", "required": False},
    ],
}

UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/140.0.0.0 Mobile Safari/537.36"


def handle(args):
    try:
        n = int(str(args.get("limit") or 10).strip())
    except ValueError:
        n = 10
    n = max(1, min(20, n))

    url = ("https://api.bilibili.com/x/web-interface/popular?ps=%d&pn=1" % n)
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=12) as r:
            j = json.loads(r.read().decode("utf-8", "replace"))
    except Exception as e:
        return None, "取榜单失败：%s" % e.__class__.__name__

    if j.get("code") != 0:
        return None, "B 站接口返回 %s" % j.get("code")

    items = (j.get("data") or {}).get("list") or []
    if not items:
        return "榜单是空的。", None

    lines = []
    for i, it in enumerate(items[:n], 1):
        title = (it.get("title") or "").strip()
        owner = ((it.get("owner") or {}).get("name") or "").strip()
        stat = it.get("stat") or {}
        views = stat.get("view") or 0
        lines.append("%d. %s\n   UP：%s · 播放 %s" % (i, title, owner, format(views, ",")))
    return "\n".join(lines)
