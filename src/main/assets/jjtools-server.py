#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""鲸鲸本地工具箱：在 Ubuntu chroot 里提供与原远程工具箱同协议的 HTTP 服务。

协议与 sdansku.fun/jj 一致，插件协议 v2：
  GET  /tools  -> {"ok":true,"protocol":2,
                   "tools":[{name,desc,params:[{name,desc,required}],plugin}],
                   "plugins":[{id,label,version,config,events,commands,file}]}
  POST /call   -> {"ok":true,"text":"..."} / {"ok":false,"error":"..."}
  GET  /status -> 当前搜索引擎、key 是否就绪、兜底状态、协议版本
  GET  /config -> {"ok":true,"config":{...}}（api_key 脱敏成 ***）
  POST /config -> {"patch":{...}} 浅合并写回 config.json，插件重新 configure
  POST /event  -> {"event":"reply.after","data":{...}} 分发给插件 on_event
鉴权：Authorization: Bearer <TOKEN>，失败返回 403。
只监听 127.0.0.1，聊天记录不出手机。

搜索后端可切换，配置放在同目录 config.json：
  {"provider": "bing", "api_key": "", "base_url": "", "fallback_to_bing": true}
  provider: bing（默认，免 key）| tavily | bocha | serper | exa
"""

import calendar
import concurrent.futures
import datetime
import hmac
import html
import json
import os
import re
import secrets
import socket
import ssl
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST = "127.0.0.1"
PORT = 38977

# 插件协议 v2：/tools 的 protocol 字段、插件 requires 里的 jjtools 约束都按这两个值走
JJTOOLS_VERSION = "2.0.0"
PROTOCOL_VERSION = 2

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
CFG_PATH = os.path.join(BASE_DIR, "config.json")
TOKEN_PATH = os.path.join(BASE_DIR, "token")


def _load_token():
    """token 不再写死在源码里：优先读同目录 token 文件（0600），没有就生成。

    App 侧部署时会把 token 写进这个文件，两边保持一致；
    随机生成只是兜底，避免「文件丢了就退回公开硬编码值」。
    """
    try:
        with open(TOKEN_PATH, "r", encoding="utf-8") as f:
            t = f.read().strip()
        if t:
            return t
    except OSError:
        pass
    t = secrets.token_urlsafe(32)
    try:
        fd = os.open(TOKEN_PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(t)
    except OSError:
        pass
    return t


TOKEN = _load_token()

DEFAULT_CFG = {
    "provider": "bing",
    "api_key": "",
    "base_url": "",
    "fallback_to_bing": True,
    "max_results": 8,
}

UA = ("Mozilla/5.0 (Linux; Android 16; Mi MIX 2S) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36")
DESK_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
           "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36")

MAX_BODY = 2 * 1024 * 1024
MAX_RESULTS = 20
DEFAULT_RESULTS = 8
MAX_TEXT = 6000

# ------------------------------------------------------------------ 限流 / 并发
# 只监听 127.0.0.1，来源基本恒为回环地址，速率限制等价于进程级总闸；
# 但按来源分桶写，未来放开监听地址时仍可直接用。
RATE_LIMIT = 120          # 每个来源在一个窗口内允许的 /call 次数
RATE_WINDOW = 60.0        # 滑动窗口长度（秒）
MAX_CONCURRENCY = 8       # 同时处理的 /call 请求数上限

_rate_lock = threading.Lock()
_rate_hits = {}           # ip -> [命中时间戳]（升序）
_rate_last_sweep = [0.0]  # 上次清理时间（只在 _rate_lock 内读写）
_call_slots = threading.BoundedSemaphore(MAX_CONCURRENCY)


def _rate_limited(ip):
    """按来源做 RATE_WINDOW 秒滑动窗口限流，超过 RATE_LIMIT 次返回 True。"""
    now = time.time()
    cut = now - RATE_WINDOW
    with _rate_lock:
        hits = [t for t in _rate_hits.get(ip, ()) if t > cut]
        if len(hits) >= RATE_LIMIT:
            _rate_hits[ip] = hits
            return True
        hits.append(now)
        _rate_hits[ip] = hits
        # 定期清理过期记录；顺带给字典设个上限兜底，防长期运行内存膨胀
        if now - _rate_last_sweep[0] > RATE_WINDOW or len(_rate_hits) > 4096:
            _rate_last_sweep[0] = now
            for k in [k for k, v in _rate_hits.items() if not v or v[-1] <= cut]:
                del _rate_hits[k]
    return False


QFT = {"day": "1", "today": "1", "week": "7", "month": "30"}
FRESH_SEC = {"day": 86400, "today": 86400, "week": 7 * 86400, "month": 30 * 86400}

STRONG_TIME = ("今天", "今日", "昨天", "昨晚", "刚刚", "刚才", "最新", "新闻",
               "大事", "实时", "突发", "官宣")
SOFT_TIME = ("最近", "这段时间", "这几天", "本周", "这周", "本月", "目前", "现在",
             "进展", "动态", "发布", "上线", "宣布", "融资", "裁员", "涨价",
             "降价", "开售", "公布", "回滚", "更新")

TIME_WORDS = ("今天", "今日", "昨天", "昨晚", "刚刚", "刚才", "最新", "最近",
              "这几天", "这两天", "这段时间", "本周", "这周", "本月", "目前",
              "现在", "实时", "眼下")
FILLER = ("帮我查一下", "帮我搜一下", "帮我看看", "帮我查", "帮我搜", "帮我",
          "请问", "麻烦问下", "我想知道", "想知道", "查一下", "搜一下",
          "搜索一下", "找一下", "有没有", "有什么", "有啥", "发生什么",
          "发生了什么", "什么情况", "怎么样", "如何呢")

NOISE_HOSTS = (
    "mi.com", "jd.com", "3.cn", "taobao.com", "tmall.com", "pinduoduo.com",
    "yangkeduo.com", "1688.com", "suning.com", "vip.com", "amazon.cn",
    "zol.com.cn", "pc6.com", "xiazaiba.com", "onlinedown.net", "cr173.com",
    "duote.com", "7down.com", "gameres.com", "downza.cn", "qqtn.com",
    "ai-bot.cn",
)

CACHE = {}
CACHE_TTL = 600.0

BUILTIN_TOOLS = [
    {
        "name": "anysearch_search",
        "plugin": "builtin",
        "label": "实时搜索",
        "desc": ("实时联网搜索（新闻、网页、文档、代码、论文）。需要最新信息、自己不知道或可能过时的时候用它，别猜。"
                 "问新闻/今天发生了什么时传 freshness=day，问近况传 week，其余可省略。"),
        "params": [
            {"name": "query", "desc": "搜索关键词或一句话问题", "required": True},
            {"name": "max_results", "desc": "返回条数 1-20，默认 8", "required": False},
            {"name": "freshness", "desc": "时间范围：day/week/month，省略则不限", "required": False},
        ],
    },
    {
        "name": "anysearch_extract",
        "plugin": "builtin",
        "label": "读网页正文",
        "desc": "读取一个公开网页的正文（纯文本），用于看完整文章。",
        "params": [
            {"name": "url", "desc": "http(s) 网页地址", "required": True},
        ],
    },
]


class ProviderUnavailable(Exception):
    pass


LOG_MAX = 2 * 1024 * 1024
LOG_KEEP = 3
LOG_PATH = os.environ.get("JJTOOLS_LOG", "/var/log/jjtools.log")
LOG_LEVEL = int(os.environ.get("JJTOOLS_LOG_LEVEL", "1"))   # 0=D 1=I 2=W 3=E
_LV = {0: "D", 1: "I", 2: "W", 3: "E"}


def _rotate_log():
    for i in range(LOG_KEEP - 1, 0, -1):
        a = "%s.%d" % (LOG_PATH, i)
        if os.path.exists(a):
            try:
                os.replace(a, "%s.%d" % (LOG_PATH, i + 1))
            except OSError:
                pass
    try:
        os.replace(LOG_PATH, LOG_PATH + ".1")
    except OSError:
        pass


def log(msg, level=1):
    if level < LOG_LEVEL:
        return
    line = "%s %s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), _LV.get(level, "I"), msg)
    try:
        if os.path.exists(LOG_PATH) and os.path.getsize(LOG_PATH) > LOG_MAX:
            _rotate_log()
        fd = os.open(LOG_PATH, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o640)
        try:
            os.write(fd, line.encode("utf-8", "replace"))
        finally:
            os.close(fd)
    except OSError:
        sys.stderr.write(line)
        sys.stderr.flush()


def harden_config():
    """启动自检：把 config.json 收紧到 0600，目录过宽只告警不阻断。

    config.json 里是明文 api_key，chmod 0600 是唯一有效的防线；
    目录权限只是提示（本机其他用户/进程能 ls 进去就有机会 cat），不阻断启动。
    """
    try:
        if os.path.exists(CFG_PATH):
            os.chmod(CFG_PATH, 0o600)
    except OSError as e:
        log("config 权限收紧失败：%s" % e.__class__.__name__, 2)
    try:
        os.stat(CFG_PATH)
    except OSError:
        return
    seen = []
    for d in (os.path.dirname(CFG_PATH), BASE_DIR):
        if not d or d in seen:
            continue
        seen.append(d)
        try:
            st = os.stat(d)
        except OSError:
            continue
        if st.st_mode & 0o007:
            log("警告：目录 %s 对 other 开放 (mode=%o)，config.json 可能被本机其他用户读取"
                % (d, st.st_mode & 0o777), 2)


# ------------------------------------------------------------------ 配置

_cfg_cache = {"mtime": None, "cfg": None}


def load_config():
    """读 config.json，按 mtime 热加载；读坏了就用默认值，不抛异常。

    协议 v2：除 DEFAULT_CFG 里的顶层键，额外保留 "plugins" 子对象
    （插件自己的配置，键是插件 id），其余未知键照旧丢弃。
    """
    try:
        mt = os.path.getmtime(CFG_PATH)
    except OSError:
        cfg = dict(DEFAULT_CFG)
        cfg["plugins"] = {}
        return cfg
    if _cfg_cache["mtime"] == mt and _cfg_cache["cfg"] is not None:
        return _cfg_cache["cfg"]
    cfg = dict(DEFAULT_CFG)
    raw = {}
    try:
        with open(CFG_PATH, "r", encoding="utf-8") as f:
            raw = json.load(f)
        if isinstance(raw, dict):
            cfg.update({k: v for k, v in raw.items() if k in DEFAULT_CFG})
    except (OSError, ValueError) as e:
        log("config 读取失败，用默认值：%s" % e)
        raw = {}
    # plugins 单独收：只认 dict 且值也是 dict 的条目
    plugins = {}
    if isinstance(raw, dict) and isinstance(raw.get("plugins"), dict):
        for pid, pv in raw["plugins"].items():
            if isinstance(pid, str) and pid and isinstance(pv, dict):
                plugins[pid] = pv
    cfg["plugins"] = plugins
    cfg["provider"] = str(cfg.get("provider") or "bing").strip().lower()
    cfg["api_key"] = str(cfg.get("api_key") or "").strip()
    cfg["base_url"] = str(cfg.get("base_url") or "").strip()
    _cfg_cache["mtime"] = mt
    _cfg_cache["cfg"] = cfg
    return cfg


def _read_raw_config():
    """读磁盘上的原始 config.json（不套默认值、不过滤键），用于合并写回。"""
    try:
        with open(CFG_PATH, "r", encoding="utf-8") as f:
            raw = json.load(f)
        if isinstance(raw, dict):
            return raw
    except (OSError, ValueError):
        pass
    return {}


def mask_config(cfg):
    """HTTP 返回用：api_key 有值就打成 ***，磁盘上仍是真实值。"""
    out = {}
    for k, v in (cfg or {}).items():
        if k == "api_key":
            out[k] = "***" if str(v or "").strip() else ""
        else:
            out[k] = v
    if not isinstance(out.get("plugins"), dict):
        out["plugins"] = {}
    return out


def update_config(patch):
    """把 patch 浅合并进 config.json 并原子写回（0600）。

    - 顶层键直接覆盖；
    - patch["plugins"] 按插件 id 再深一层合并（{插件id: {字段: 值}}）；
    - plugins 不允许被覆盖成非 dict。
    返回 (新配置, 错误原因)。
    """
    if not isinstance(patch, dict) or not patch:
        return None, "patch 为空或不是对象"
    new = dict(_read_raw_config())
    for k, v in patch.items():
        if not isinstance(k, str) or not k:
            return None, "patch 的键必须是字符串"
        if k == "plugins":
            if not isinstance(v, dict):
                return None, "plugins 必须是对象"
            cur = new.get("plugins")
            cur = dict(cur) if isinstance(cur, dict) else {}
            for pid, pv in v.items():
                if not isinstance(pid, str) or not pid:
                    return None, "插件 id 必须是字符串"
                if not isinstance(pv, dict):
                    return None, "插件 %s 的配置必须是对象" % pid
                base = cur.get(pid)
                base = dict(base) if isinstance(base, dict) else {}
                base.update(pv)
                cur[pid] = base
            new["plugins"] = cur
        else:
            if k in ("provider", "api_key", "base_url") and not isinstance(v, str):
                return None, "%s 必须是字符串" % k
            new[k] = v

    tmp = None
    try:
        d = os.path.dirname(CFG_PATH) or "."
        fd, tmp = tempfile.mkstemp(prefix=".config-", suffix=".tmp", dir=d)
        try:
            os.fchmod(fd, 0o600)
        except OSError:
            pass
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(new, f, ensure_ascii=False, indent=2)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, CFG_PATH)
        tmp = None
    except OSError as e:
        return None, "写配置失败：%s" % e.__class__.__name__
    finally:
        if tmp:
            try:
                os.unlink(tmp)
            except OSError:
                pass
    try:
        os.chmod(CFG_PATH, 0o600)
    except OSError as e:
        log("config 权限收紧失败：%s" % e.__class__.__name__, 2)
    _cfg_cache["mtime"] = None
    _cfg_cache["cfg"] = None
    log("config 已更新 keys=%s" % ",".join(sorted(patch.keys())))
    return load_config(), None


# ------------------------------------------------------------------ HTTP

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """禁止 urllib 自动跟随 302：跳转目标必须重新校验，否则内网防护形同虚设。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_CTX = ssl.create_default_context()
_OPENER = urllib.request.build_opener(_NoRedirect,
                                      urllib.request.HTTPSHandler(context=_CTX))


def _host_blocked(host):
    host = (host or "").lower()
    return (not host) or host in ("localhost", "::1") or any(
        host.startswith(b) for b in BLOCK_HOSTS)


def http_get(url, timeout=15, ua=None, _hops=0):
    req = urllib.request.Request(url, headers={
        "User-Agent": ua or UA,
        "Accept": "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Accept-Encoding": "identity",
    })
    try:
        r = _OPENER.open(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        # 手动跟跳，每一跳都过内网校验，最多 3 跳
        if e.code in (301, 302, 303, 307, 308) and _hops < 3:
            loc = e.headers.get("Location")
            if loc:
                target = urllib.parse.urljoin(url, loc)
                p = urllib.parse.urlparse(target)
                if p.scheme not in ("http", "https") or _host_blocked(p.hostname):
                    raise urllib.error.URLError("redirect to blocked host")
                return http_get(target, timeout, ua, _hops + 1)
        raise
    with r:
        raw = r.read(MAX_BODY + 1)
        if len(raw) > MAX_BODY:
            raw = raw[:MAX_BODY]
        charset = "utf-8"
        ctype = r.headers.get("Content-Type", "") or ""
        m = re.search(r"charset=([\w-]+)", ctype, re.I)
        if m:
            charset = m.group(1)
        try:
            return raw.decode(charset, "replace")
        except LookupError:
            return raw.decode("utf-8", "replace")


def post_json(url, payload, headers=None, timeout=25):
    h = {"Content-Type": "application/json", "Accept": "application/json",
         "User-Agent": UA, "Accept-Encoding": "identity"}
    if headers:
        h.update(headers)
    req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"), headers=h)
    ctx = ssl.create_default_context()
    with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
        return json.loads(r.read(MAX_BODY).decode("utf-8", "replace"))


# ------------------------------------------------------------------ 通用处理

def strip_tags(s):
    s = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", " ", s)
    s = re.sub(r"(?s)<!--.*?-->", " ", s)
    s = re.sub(r"(?i)<br\s*/?>", "\n", s)
    s = re.sub(r"(?i)</(p|div|li|h[1-6]|tr)>", "\n", s)
    s = re.sub(r"(?s)<[^>]+>", " ", s)
    s = html.unescape(s)
    s = re.sub(r"[ \t\u00a0]+", " ", s)
    s = re.sub(r"\n\s*\n+", "\n", s)
    return s.strip()


def is_noise(link, title):
    try:
        host = (urllib.parse.urlparse(link).hostname or "").lower()
    except ValueError:
        return True
    if not host:
        return True
    for bad in NOISE_HOSTS:
        if host == bad or host.endswith("." + bad):
            return True
    if "/search?" in link:
        return True
    if not title:
        return True
    return False


def recency_score(snippet):
    """从摘要开头的"14 小时之前 / 5 天之前 / 2024年9月17日"估新鲜度，越小越新。"""
    if not snippet:
        return 900
    m = re.match(r"\s*(\d+)\s*分钟", snippet)
    if m:
        return 0
    m = re.match(r"\s*(\d+)\s*小时", snippet)
    if m:
        return int(m.group(1))
    m = re.match(r"\s*(\d+)\s*天", snippet)
    if m:
        return int(m.group(1)) * 24
    m = re.match(r"\s*(\d+)\s*周", snippet)
    if m:
        return int(m.group(1)) * 24 * 7
    m = re.match(r"\s*(\d+)\s*个?月", snippet)
    if m:
        return int(m.group(1)) * 24 * 30
    if re.match(r"\s*\d{4}年", snippet):
        return 900
    return 600


def dedupe(rows):
    out = []
    seen = set()
    host_count = {}
    for row in rows:
        title, link = row[0], row[1]
        if is_noise(link, title):
            continue
        key = link.split("#")[0].rstrip("/")
        if key in seen:
            continue
        host = (urllib.parse.urlparse(link).hostname or "").lower()
        if host_count.get(host, 0) >= 2:
            continue
        seen.add(key)
        host_count[host] = host_count.get(host, 0) + 1
        out.append(row)
    return out


# ------------------------------------------------------------------ 内置 Bing（免 key）

def bing_html(query, want, freshness):
    q = urllib.parse.quote_plus(query)
    base = ("https://cn.bing.com/search?q=%s&count=%d&setlang=zh-CN&form=QBLH"
            % (q, max(want * 2, 10)))
    qft = QFT.get((freshness or "").strip().lower())
    page = None
    if qft:
        try:
            page = http_get(base + "&qft=" + urllib.parse.quote('interval="%s"' % qft), ua=DESK_UA)
        except Exception:
            page = None
    if not page:
        page = http_get(base, ua=DESK_UA)

    rows = []
    for block in re.findall(r'(?is)<li class="b_algo".*?</li>', page):
        m = re.search(r'(?is)<h2[^>]*>\s*(?:<[^>]+>\s*)*<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>', block)
        if not m:
            continue
        link = html.unescape(m.group(1))
        title = strip_tags(m.group(2))
        if link.startswith("/"):
            link = "https://cn.bing.com" + link
        sm = re.search(r'(?is)<p[^>]*>(.*?)</p>', block)
        snippet = strip_tags(sm.group(1)) if sm else ""
        rows.append((title, link, snippet))
        if len(rows) >= want * 3:
            break
    rows = dedupe(rows)
    rows.sort(key=lambda r: recency_score(r[2]))
    return rows[:want]


MONTHS = {"1月": 1, "2月": 2, "3月": 3, "4月": 4, "5月": 5, "6月": 6,
          "7月": 7, "8月": 8, "9月": 9, "10月": 10, "11月": 11, "12月": 12,
          "Jan": 1, "Feb": 2, "Mar": 3, "Apr": 4, "May": 5, "Jun": 6,
          "Jul": 7, "Aug": 8, "Sep": 9, "Oct": 10, "Nov": 11, "Dec": 12}


def parse_pubdate(s):
    if not s:
        return None
    m = re.search(r"(\d{1,2})\s*([^\s,]+)\s*(\d{4})\s+(\d{2}):(\d{2}):(\d{2})", s)
    if not m:
        return None
    mon = MONTHS.get(m.group(2)) or MONTHS.get(m.group(2)[:3]) or MONTHS.get(m.group(2) + "月")
    if not mon:
        return None
    try:
        return calendar.timegm((int(m.group(3)), mon, int(m.group(1)),
                                int(m.group(4)), int(m.group(5)), int(m.group(6)), 0, 0, 0))
    except ValueError:
        return None


def bing_rss(query, want, freshness):
    q = urllib.parse.quote_plus(query)
    url = "https://cn.bing.com/search?q=%s&format=rss&count=%d" % (q, max(want * 2, 10))
    page = http_get(url, ua=DESK_UA)
    now = time.time()
    window = FRESH_SEC.get((freshness or "").strip().lower())
    rows = []
    for it in re.findall(r"(?s)<item>(.*?)</item>", page):
        tm = re.search(r"(?s)<title>(.*?)</title>", it)
        lm = re.search(r"(?s)<link>(.*?)</link>", it)
        dm = re.search(r"(?s)<description>(.*?)</description>", it)
        pm = re.search(r"(?s)<pubDate>(.*?)</pubDate>", it)
        if not tm or not lm:
            continue
        title = html.unescape(re.sub(r"(?s)<[^>]+>", "", tm.group(1))).strip()
        link = html.unescape(lm.group(1).strip())
        snippet = html.unescape(re.sub(r"(?s)<[^>]+>", " ", dm.group(1))).strip() if dm else ""
        snippet = re.sub(r"\s+", " ", snippet)
        ts = parse_pubdate(pm.group(1) if pm else "")
        if window and ts and now - ts > window:
            continue
        rows.append((title, link, snippet, ts or 0))
    if not rows:
        return []
    rows.sort(key=lambda r: -r[3])
    return [(t, l, s) for (t, l, s, _ts) in dedupe(rows)][:want]


def search_bing(query, want, freshness, cfg):
    try:
        res = bing_html(query, want, freshness)
    except (urllib.error.URLError, socket.timeout, ssl.SSLError, OSError):
        res = []
    if res:
        return res
    return bing_rss(query, want, freshness)


# ------------------------------------------------------------------ 外部 API（填 key 即可用）

def _need_key(cfg, name):
    key = cfg.get("api_key") or ""
    if not key:
        raise ProviderUnavailable("%s 没配 api_key" % name)
    return key


def search_tavily(query, want, freshness, cfg):
    key = _need_key(cfg, "tavily")
    url = cfg.get("base_url") or "https://api.tavily.com/search"
    body = {"api_key": key, "query": query, "max_results": want,
            "search_depth": "basic", "include_answer": False}
    days = {"day": 1, "today": 1, "week": 7, "month": 30}.get(freshness or "")
    if days:
        body["days"] = days
    j = post_json(url, body)
    rows = [(it.get("title") or "", it.get("url") or "", (it.get("content") or "")[:500])
            for it in (j.get("results") or [])]
    return dedupe(rows)[:want]


def search_bocha(query, want, freshness, cfg):
    key = _need_key(cfg, "bocha")
    url = cfg.get("base_url") or "https://api.bochaai.com/v1/web-search"
    body = {"query": query, "summary": True, "count": want, "page": 1}
    fr = {"day": "oneDay", "today": "oneDay", "week": "oneWeek", "month": "oneMonth"}.get(freshness or "")
    if fr:
        body["freshness"] = fr
    j = post_json(url, body, {"Authorization": "Bearer " + key})
    pages = ((j.get("data") or {}).get("webPages") or {}).get("value") or []
    rows = [(it.get("name") or "", it.get("url") or "",
             (it.get("summary") or it.get("snippet") or "")[:500]) for it in pages]
    return dedupe(rows)[:want]


def search_serper(query, want, freshness, cfg):
    key = _need_key(cfg, "serper")
    url = cfg.get("base_url") or "https://google.serper.dev/search"
    body = {"q": query, "num": want}
    tbs = {"day": "qdr:d", "today": "qdr:d", "week": "qdr:w", "month": "qdr:m"}.get(freshness or "")
    if tbs:
        body["tbs"] = tbs
    j = post_json(url, body, {"X-API-KEY": key})
    rows = [(it.get("title") or "", it.get("link") or "", (it.get("snippet") or "")[:500])
            for it in (j.get("organic") or [])]
    return dedupe(rows)[:want]


def search_exa(query, want, freshness, cfg):
    key = _need_key(cfg, "exa")
    url = cfg.get("base_url") or "https://api.exa.ai/search"
    body = {"query": query, "numResults": want,
            "contents": {"text": {"maxCharacters": 700}}}
    window = FRESH_SEC.get(freshness or "")
    if window:
        start = datetime.datetime.utcnow() - datetime.timedelta(seconds=window)
        body["startPublishedDate"] = start.strftime("%Y-%m-%dT%H:%M:%S.000Z")
    j = post_json(url, body, {"x-api-key": key})
    rows = [(it.get("title") or "", it.get("url") or "", (it.get("text") or "")[:500])
            for it in (j.get("results") or [])]
    return dedupe(rows)[:want]


PROVIDERS = {
    "bing": search_bing,
    "tavily": search_tavily,
    "bocha": search_bocha,
    "serper": search_serper,
    "exa": search_exa,
}


# ------------------------------------------------------------------ 查询处理

def clean_query(query, drop_time):
    """把「今天 AI 圈有什么大事」这类口语收敛成「AI 圈」。"""
    s = query
    if drop_time:
        for w in TIME_WORDS:
            s = s.replace(w, " ")
    for w in FILLER:
        s = s.replace(w, " ")
    s = re.sub(r"[，。！？、~～,?!\s]+", " ", s).strip()
    return s if len(s) >= 2 else query


def auto_freshness(query):
    q = query or ""
    if any(w in q for w in STRONG_TIME):
        return "day"
    if any(w in q for w in SOFT_TIME):
        return "week"
    return ""


def do_search(args):
    query = (args.get("query") or "").strip()
    if not query:
        return None, "缺少 query 参数"
    cfg = load_config()
    try:
        want = int(str(args.get("max_results") or cfg.get("max_results") or DEFAULT_RESULTS).strip())
    except (ValueError, TypeError):
        want = DEFAULT_RESULTS
    want = max(1, min(MAX_RESULTS, want))

    freshness = (args.get("freshness") or "").strip().lower()
    auto = ""
    if not freshness:
        auto = auto_freshness(query)
        freshness = auto

    eff = clean_query(query, bool(freshness))
    provider = (cfg.get("provider") or "bing").lower()
    log("query len=%d fresh=%r provider=%s" % (len(query or ""), freshness, provider), 0)

    rows = []
    used = provider
    note = ""
    if provider != "bing":
        fn = PROVIDERS.get(provider)
        if fn is None:
            note = "（未知 provider「%s」）" % provider
            used = "bing"
        else:
            try:
                rows = fn(eff, want, freshness, cfg)
            except ProviderUnavailable as e:
                note = "（%s 不可用：%s）" % (provider, e)
                used = "bing"
            except Exception as e:
                note = "（%s 出错：%s）" % (provider, e.__class__.__name__)
                used = "bing"
            if not rows and not note:
                note = "（%s 没返回结果）" % provider
                used = "bing"
    if used == "bing" and not rows:
        try:
            rows = search_bing(eff, want, freshness, cfg)
        except (urllib.error.URLError, socket.timeout, ssl.SSLError, OSError) as e:
            return None, "搜索请求失败：%s" % e.__class__.__name__

    if not rows:
        return "没有搜到结果。" + note, None

    lines = []
    head = []
    if freshness:
        head.append("按时间筛：%s%s" % (freshness, "，自动" if auto else ""))
    head.append("引擎：%s" % used)
    lines.append("（%s）%s" % ("；".join(head), note))
    for i, (title, link, snippet) in enumerate(rows, 1):
        lines.append("%d. %s\n   %s\n   %s" % (i, title, link, snippet))
    return "\n".join(lines)[:MAX_TEXT], None


BLOCK_HOSTS = ("127.", "localhost", "10.", "172.16.", "172.17.", "172.18.", "172.19.",
               "172.2", "172.30.", "172.31.", "192.168.", "169.254.", "0.", "::1")


def do_extract(args):
    url = (args.get("url") or "").strip()
    if not url:
        return None, "缺少 url 参数"
    if not re.match(r"(?i)^https?://", url):
        return None, "只支持 http/https 地址"
    try:
        host = (urllib.parse.urlparse(url).hostname or "").lower()
    except ValueError:
        return None, "地址不合法"
    if _host_blocked(host):
        return None, "不允许访问内网或本机地址"
    try:
        page = http_get(url, timeout=20)
    except (urllib.error.URLError, socket.timeout, ssl.SSLError, OSError) as e:
        return None, "取网页失败：%s" % e.__class__.__name__

    m = re.search(r"(?is)<title[^>]*>(.*?)</title>", page)
    title = strip_tags(m.group(1)) if m else ""
    body = page
    for pat in (r"(?is)<article[^>]*>(.*?)</article>",
                r"(?is)<main[^>]*>(.*?)</main>",
                r"(?is)<body[^>]*>(.*?)</body>"):
        mm = re.search(pat, body)
        if mm and len(strip_tags(mm.group(1))) > 200:
            body = mm.group(1)
            break
    text = strip_tags(body)
    if not text:
        return "这个页面没有可读正文。", None
    head = ("标题：%s\n\n" % title) if title else ""
    return (head + text)[:MAX_TEXT], None


def cache_get(key):
    hit = CACHE.get(key)
    if not hit:
        return None
    if time.time() - hit[0] > CACHE_TTL:
        CACHE.pop(key, None)
        return None
    return hit[1]


def cache_put(key, text):
    if len(CACHE) > 200:
        CACHE.clear()
    CACHE[key] = (time.time(), text)


# ------------------------------------------------------------------ 插件（协议 v2）

PLUGIN_DIR = os.path.join(BASE_DIR, "tools")
_plugins = {
    "mtime": None,
    "specs": [],            # 工具描述，每项带 plugin 字段
    "handlers": {},         # 工具名 -> handle
    "errors": [],           # 加载期错误（/status 会带出去）
    "manifests": [],        # 插件清单（/tools 的 plugins）
    "event_handlers": {},   # 事件名 -> [(plugin_id, on_event)]
    "configures": {},       # plugin_id -> configure
}
_plugins_lock = threading.RLock()

CFG_TYPES = ("int", "string", "bool", "enum")
EVENT_TIMEOUT = 0.2         # /event 每个处理器的等待上限（秒）


def _ver_tuple(s):
    """把 "2.0.1" 拆成 [2, 0, 1]；非数字段忽略，保证比较不会抛。"""
    out = []
    for part in re.split(r"[.\-+_]", str(s or "").strip()):
        m = re.match(r"^(\d+)", part)
        if m:
            out.append(int(m.group(1)))
    return out or [0]


def _ver_cmp(a, b):
    A, B = _ver_tuple(a), _ver_tuple(b)
    n = max(len(A), len(B))
    A = A + [0] * (n - len(A))
    B = B + [0] * (n - len(B))
    return (A > B) - (A < B)


def check_requires(requires):
    """校验 PLUGIN["requires"]，只认 >=、==、> 三种前缀。返回 (ok, reason)。"""
    if not requires:
        return True, ""
    if not isinstance(requires, dict):
        return False, "requires 必须是对象"
    for key, expr in requires.items():
        if str(key) != "jjtools":
            # 只约束 jjtools；其它依赖名本机无从判断，忽略而不阻断
            log("plugin requires 忽略未知依赖 %s" % key, 0)
            continue
        e = str(expr or "").strip()
        m = re.match(r"^(>=|==|>)\s*(\d+(?:\.\d+)*)$", e)
        if not m:
            return False, "requires 表达式不支持：%r" % e
        op, want = m.group(1), m.group(2)
        c = _ver_cmp(JJTOOLS_VERSION, want)
        ok = (c > 0) if op == ">" else (c == 0) if op == "==" else (c >= 0)
        if not ok:
            return False, "需要 jjtools%s，当前 %s" % (e, JJTOOLS_VERSION)
    return True, ""


def _norm_cfg_fields(raw):
    """规范化 PLUGIN["config"]：坏字段直接丢掉，不让整个插件加载失败。"""
    out = []
    if not isinstance(raw, list):
        return out
    for it in raw[:32]:
        if not isinstance(it, dict):
            continue
        key = str(it.get("key") or "").strip()
        if not key or len(key) > 40:
            continue
        typ = str(it.get("type") or "string").strip().lower()
        if typ not in CFG_TYPES:
            typ = "string"
        f = {"key": key, "type": typ, "default": it.get("default"),
             "label": str(it.get("label") or key)[:60]}
        if typ == "enum":
            opts = it.get("options")
            f["options"] = [str(o)[:60] for o in opts] if isinstance(opts, list) else []
            if f["options"] and f["default"] not in f["options"]:
                f["default"] = f["options"][0]
        out.append(f)
    return out


def get_plugin_config(plugin_id):
    """取插件当前配置：manifest 的 config[].default 打底，config.json 的值覆盖。"""
    pid = str(plugin_id or "").strip()
    vals = {}
    if not pid:
        return vals
    load_plugins()      # 保证 manifests 就绪（命中 mtime 时是空转）
    for m in _plugins.get("manifests") or []:
        if m.get("id") == pid:
            for f in m.get("config") or []:
                vals[f["key"]] = f.get("default")
            break
    cur = (load_config().get("plugins") or {}).get(pid)
    if isinstance(cur, dict):
        for k, v in cur.items():
            if isinstance(k, str):
                vals[k] = v
    return vals


def _plugin_from_module(mod, fn, plugin_ids):
    """把模块解析成 (manifest, tools, handle, on_event, configure)；返回 str 表示错误。"""
    handle = getattr(mod, "handle", None)
    on_event = getattr(mod, "on_event", None)
    configure = getattr(mod, "configure", None)
    handle = handle if callable(handle) else None
    on_event = on_event if callable(on_event) else None
    configure = configure if callable(configure) else None
    decl = getattr(mod, "PLUGIN", None)
    old_tool = getattr(mod, "TOOL", None)

    if isinstance(decl, dict):
        # 新格式：PLUGIN dict
        pid = str(decl.get("id") or "").strip() or fn[:-3]
        label = str(decl.get("label") or pid)
        version = str(decl.get("version") or "0.0.0")
        ok, why = check_requires(decl.get("requires"))
        if not ok:
            return "%s: %s" % (fn, why)
        tools = decl.get("tools")
        if not isinstance(tools, list) or not tools:
            tools = [old_tool] if isinstance(old_tool, dict) else []
        evs = decl.get("events")
        events = ([str(e).strip() for e in evs if str(e).strip()]
                  if isinstance(evs, list) else [])
        cms = decl.get("commands")
        commands = ([str(c).strip() for c in cms if str(c).strip()]
                    if isinstance(cms, list) else [])
        cfg_fields = _norm_cfg_fields(decl.get("config"))
    elif isinstance(old_tool, dict):
        # 旧格式：TOOL + handle，等价于一个只有单工具的 PLUGIN
        pid = fn[:-3]
        label = str(old_tool.get("label") or old_tool.get("name") or pid)
        version = "0.0.0"
        tools = [old_tool]
        events, commands, cfg_fields = [], [], []
    else:
        return "%s: 缺 TOOL 或 handle" % fn

    if not pid or len(pid) > 32:
        return "%s: 插件 id 不合法（1-32 字符）" % fn
    if pid in plugin_ids:
        return "%s: 插件 id %s 重复" % (fn, pid)
    if tools and not handle:
        return "%s: 有 tools 但没有 handle" % fn

    perms = decl.get("permissions") if isinstance(decl, dict) else None
    permissions = ([str(x).strip() for x in perms if str(x).strip()] if isinstance(perms, list) else [])
    tool_names = [str(t.get("name") or "").strip() for t in tools
                  if isinstance(t, dict) and str(t.get("name") or "").strip()]
    manifest = {
        "id": pid,
        "label": label[:40],
        "version": version[:20],
        "config": cfg_fields,
        "events": events,
        "commands": commands,
        "permissions": permissions,
        "toolNames": tool_names,
        "file": fn,
    }
    return manifest, tools, handle, on_event, configure


def load_plugins():
    """扫描 tools/*.py，支持两种插件定义（协议 v2 向后兼容协议 1）。

    旧格式（协议 1，照旧能用）：
        TOOL = {"name": "...", "desc": "...",
                "params": [{"name": "...", "desc": "...", "required": True}]}
        def handle(args):        # args 是 dict
            return "给模型看的文本"   # 或 (text, None) / (None, "错误原因")

    新格式（协议 2）：
        PLUGIN = {
            "id": "weather",                 # 必填，唯一，<=32
            "label": "天气", "version": "1.0.0",
            "requires": {"jjtools": ">=2.0.0"},
            "config": [{"key": "city", "type": "string", "default": "北京",
                        "label": "城市"}],
            "events": ["reply.after"],
            "tools": [TOOL, ...],
            "commands": ["/weather"],
        }
        def handle(args): ...
        def on_event(evt, data): ...
        def configure(cfg): ...

    支持热加载：tools 目录 mtime 或文件列表变了就重新扫描，不用重启服务。
    任何插件内部异常都只记进 errors，不往上抛。
    """
    with _plugins_lock:
        try:
            mt = os.path.getmtime(PLUGIN_DIR)
            names = sorted(os.listdir(PLUGIN_DIR))
        except OSError:
            _plugins.update({"mtime": None, "specs": [], "handlers": {},
                             "errors": [], "manifests": [],
                             "event_handlers": {}, "configures": {}})
            return _plugins

        stamp = (mt, tuple(names))
        if _plugins["mtime"] == stamp:
            return _plugins

        specs, handlers, errors = [], {}, []
        manifests, event_handlers, configures = [], {}, {}
        plugin_ids = set()

        for fn in names:
            if not fn.endswith(".py") or fn.startswith("_"):
                continue
            path = os.path.join(PLUGIN_DIR, fn)
            mod_name = "jjtool_" + fn[:-3]
            # 插件是 root 身份 exec_module 的，先确认属主/权限没被别人动过
            try:
                st = os.stat(path)
            except OSError as e:
                errors.append("%s: stat 失败 %s，已跳过" % (fn, e.__class__.__name__))
                log("plugin skip %s stat_fail=%s" % (fn, e.__class__.__name__), 2)
                continue
            if st.st_uid != 0 or (st.st_mode & 0o022):
                errors.append("%s: 属主/权限不安全，已跳过" % fn)
                log("plugin skip %s uid=%d mode=%o" % (fn, st.st_uid, st.st_mode & 0o777), 2)
                continue
            try:
                import importlib.util
                spec = importlib.util.spec_from_file_location(mod_name, path)
                mod = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(mod)
            except Exception as e:
                errors.append("%s: %s" % (fn, e.__class__.__name__))
                log("plugin load fail %s %s" % (fn, e.__class__.__name__), 2)
                continue

            try:
                got = _plugin_from_module(mod, fn, plugin_ids)
            except Exception as e:
                errors.append("%s: %s" % (fn, e.__class__.__name__))
                continue
            if isinstance(got, str):
                errors.append(got)
                log("plugin skip %s: %s" % (fn, got), 2)
                continue
            manifest, tools, handle, on_event, configure = got
            pid = manifest["id"]

            # 工具注册：名字唯一、合法，specs 带 plugin 字段
            tool_specs, bad = [], None
            for t in tools:
                if not isinstance(t, dict):
                    continue
                name = str(t.get("name") or "").strip()
                if not name or len(name) > 48:
                    bad = "%s: name 不合法" % fn
                    break
                if name in handlers:
                    bad = "%s: 工具名 %s 重复" % (fn, name)
                    break
                params = t.get("params") or []
                if not isinstance(params, list):
                    params = []
                tool_specs.append({
                    "name": name,
                    "label": str(t.get("label") or name)[:40],
                    "desc": str(t.get("desc") or "")[:200],
                    "params": params[:6],
                    "plugin": pid,
                })
                handlers[name] = handle
            if bad:
                for n in [s["name"] for s in tool_specs]:
                    handlers.pop(n, None)
                errors.append(bad)
                log("plugin skip %s: %s" % (fn, bad), 2)
                continue

            plugin_ids.add(pid)
            manifests.append(manifest)
            specs.extend(tool_specs)
            if on_event:
                for ev in manifest["events"]:
                    event_handlers.setdefault(ev, []).append((pid, on_event))
            if configure:
                configures[pid] = configure

        _plugins.update({"mtime": stamp, "specs": specs, "handlers": handlers,
                         "errors": errors, "manifests": manifests,
                         "event_handlers": event_handlers,
                         "configures": configures})

        # 加载完立刻按当前配置跑一次 configure；坏插件只记错误
        for pid, fn_conf in list(configures.items()):
            try:
                fn_conf(get_plugin_config(pid))
            except Exception as e:
                errors.append("%s: configure 失败 %s" % (pid, e.__class__.__name__))
                log("plugin configure fail %s %s" % (pid, e.__class__.__name__), 2)

        log("plugins loaded n=%d tools=%d errors=%s"
            % (len(manifests), len(specs), errors or "无"))
        return _plugins


def plugin_manifests():
    """当前已加载插件的清单（/tools 的 plugins 字段）。"""
    return list(load_plugins().get("manifests") or [])


def reconfigure_plugins():
    """配置变更后，把所有有 configure 的插件重新 configure 一次。"""
    load_plugins()
    errs = []
    for pid, fn_conf in list((_plugins.get("configures") or {}).items()):
        try:
            fn_conf(get_plugin_config(pid))
        except Exception as e:
            errs.append("%s: %s" % (pid, e.__class__.__name__))
            log("plugin configure fail %s %s" % (pid, e.__class__.__name__), 2)
    return errs


def dispatch_event(event, data):
    """把事件分发给所有 on_event；每个处理器独立线程 + 0.2s 超时，不阻塞调用方。

    返回 (处理器总数, 超时的插件 id 列表, 出错的插件 id 列表)。
    """
    ev = str(event or "").strip()
    pairs = list((load_plugins().get("event_handlers") or {}).get(ev) or [])
    timeouts, errs = [], []
    for pid, fn in pairs:
        ex = concurrent.futures.ThreadPoolExecutor(max_workers=1)
        try:
            fut = ex.submit(fn, ev, data)
            try:
                fut.result(timeout=EVENT_TIMEOUT)
            except concurrent.futures.TimeoutError:
                if fut.done():
                    errs.append(pid)
                    log("event %s handler %s raise timeout" % (ev, pid), 2)
                else:
                    timeouts.append(pid)
                    log("event %s handler %s timeout" % (ev, pid), 2)
            except Exception as e:
                errs.append(pid)
                log("event %s handler %s fail %s" % (ev, pid, e.__class__.__name__), 2)
        except Exception as e:
            errs.append(pid)
            log("event %s submit %s fail %s" % (ev, pid, e.__class__.__name__), 2)
        finally:
            try:
                ex.shutdown(wait=False)
            except Exception:
                pass
    if pairs:
        log("event %s handlers=%d timeout=%s errors=%s"
            % (ev, len(pairs), timeouts or "无", errs or "无"))
    return len(pairs), timeouts, errs


def all_tools():
    pl = load_plugins()
    return BUILTIN_TOOLS + pl["specs"]


def call_tool(name, args):
    if name == "anysearch_search":
        return do_search(args)
    if name == "anysearch_extract":
        return do_extract(args)
    pl = load_plugins()
    fn = pl["handlers"].get(name)
    if fn is None:
        return None, "没有这个工具"
    try:
        out = fn(args if isinstance(args, dict) else {})
    except Exception as e:
        log("plugin_fail %s %s" % (name, e.__class__.__name__))
        return None, "插件出错：%s" % e.__class__.__name__
    if isinstance(out, tuple):
        text, err = (out + (None, None))[:2]
        return text, err
    return (str(out) if out is not None else ""), None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "JingjingTools/1.2"

    def log_message(self, fmt, *a):
        if getattr(self, "path", "").startswith("/ping"):
            return
        log("%s %s" % (self.address_string(), fmt % a), 0)

    def _auth_ok(self):
        hdr = (self.headers.get("Authorization", "") or "").strip()
        # 常量时间比较，别给本地进程留时序侧信道
        return hmac.compare_digest(hdr.encode("utf-8", "replace"),
                                   ("Bearer " + TOKEN).encode("utf-8", "replace"))

    def _send(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _read_json_body(self, limit=64000):
        """读 JSON 请求体；返回 (obj, 错误原因)。"""
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except (TypeError, ValueError):
            n = 0
        if n <= 0 or n > limit:
            return None, "请求体为空或过大"
        try:
            return json.loads(self.rfile.read(n).decode("utf-8", "replace")), None
        except (ValueError, OSError):
            return None, "请求体不是 JSON"

    def do_GET(self):
        path = self.path.split("?")[0].rstrip("/") or "/"
        if path == "/ping":
            return self._send(200, {"ok": True, "service": "jjtools"})
        if path == "/status":
            if not self._auth_ok():
                return self._send(403, {"ok": False, "error": "token 不对"})
            cfg = load_config()
            pl = load_plugins()
            return self._send(200, {
                "ok": True,
                "protocol": PROTOCOL_VERSION,
                "jjtools_version": JJTOOLS_VERSION,
                "provider": cfg.get("provider"),
                "available": sorted(PROVIDERS.keys()),
                "key_configured": bool(cfg.get("api_key")),
                "fallback_to_bing": bool(cfg.get("fallback_to_bing", True)),
                "config": CFG_PATH,
                "plugins": [t["name"] for t in pl["specs"]],
                "plugin_ids": [m["id"] for m in pl["manifests"]],
                "plugin_errors": pl["errors"],
            })
        if path == "/tools":
            if not self._auth_ok():
                return self._send(403, {"ok": False, "error": "token 不对"})
            return self._send(200, {"ok": True, "protocol": PROTOCOL_VERSION,
                                    "tools": all_tools(),
                                    "plugins": plugin_manifests()})
        if path == "/config":
            if not self._auth_ok():
                return self._send(403, {"ok": False, "error": "token 不对"})
            return self._send(200, {"ok": True, "config": mask_config(load_config())})
        return self._send(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        path = self.path.split("?")[0].rstrip("/") or "/"
        ip = (self.client_address[0] if self.client_address else "") or "unknown"
        if path == "/config":
            # 改配置：鉴权 + 限流，不占 /call 的并发槽（写文件很快）
            if not self._auth_ok():
                return self._send(403, {"ok": False, "error": "token 不对"})
            if _rate_limited(ip):
                log("config blocked rate_limit ip=%s" % ip, 2)
                return self._send(429, {"ok": False, "error": "rate limited"})
            return self._do_config()
        if path == "/event":
            return self._do_event()
        if path != "/call":
            return self._send(404, {"ok": False, "error": "not found"})
        if _rate_limited(ip):
            log("call blocked rate_limit ip=%s" % ip, 2)
            return self._send(429, {"ok": False, "error": "rate limited"})
        if not _call_slots.acquire(blocking=False):
            log("call blocked busy ip=%s" % ip, 2)
            return self._send(503, {"ok": False, "error": "busy"})
        try:
            return self._do_call()
        finally:
            _call_slots.release()

    def _do_call(self):
        """真正的 /call 处理；进来时已占住并发槽位，由 do_POST 负责释放。"""
        if not self._auth_ok():
            return self._send(403, {"ok": False, "error": "token 不对"})
        try:
            n = int(self.headers.get("Content-Length") or 0)
            if n <= 0 or n > 64000:
                return self._send(200, {"ok": False, "error": "请求体为空或过大"})
            req = json.loads(self.rfile.read(n).decode("utf-8", "replace"))
        except (ValueError, OSError):
            return self._send(200, {"ok": False, "error": "请求体不是 JSON"})

        name = (req.get("name") or "").strip()
        args = req.get("args") or {}
        if not isinstance(args, dict):
            args = {}
        t0 = time.time()
        ck = name + "|" + json.dumps(args, ensure_ascii=False, sort_keys=True)
        text = cache_get(ck)
        if text is not None:
            log("call %s cache_hit" % name)
            return self._send(200, {"ok": True, "text": text})
        text, err = call_tool(name, args)
        cost = int((time.time() - t0) * 1000)
        if err:
            log("call %s fail %s (%dms)" % (name, err, cost))
            return self._send(200, {"ok": False, "error": err})
        cache_put(ck, text or "")
        log("call %s ok len=%d (%dms)" % (name, len(text or ""), cost))
        return self._send(200, {"ok": True, "text": text or ""})


    def _do_config(self):
        """POST /config：{"patch": {...}} 浅合并进 config.json 后重新 configure 插件。"""
        req, err = self._read_json_body()
        if err:
            return self._send(200, {"ok": False, "error": err})
        patch = req.get("patch") if isinstance(req, dict) else None
        if not isinstance(patch, dict) or not patch:
            return self._send(200, {"ok": False, "error": "缺少 patch 对象"})
        cfg, err = update_config(patch)
        if err:
            return self._send(200, {"ok": False, "error": err})
        errs = reconfigure_plugins()
        if errs:
            log("config reconfigure errors=%s" % errs, 2)
        return self._send(200, {"ok": True, "config": mask_config(cfg)})

    def _do_event(self):
        """POST /event：{"event": "reply.after", "data": {...}} 分发给插件。"""
        if not self._auth_ok():
            return self._send(403, {"ok": False, "error": "token 不对"})
        req, err = self._read_json_body()
        if err:
            return self._send(200, {"ok": False, "error": err})
        ev = (req.get("event") or "").strip() if isinstance(req, dict) else ""
        if not ev:
            return self._send(200, {"ok": False, "error": "缺少 event"})
        data = req.get("data")
        if not isinstance(data, dict):
            data = {}
        n, timeouts, errs = dispatch_event(ev, data)
        return self._send(200, {"ok": True, "event": ev, "handlers": n,
                                "timeout": timeouts, "errors": errs})


class _Server(ThreadingHTTPServer):
    """本地服务：每请求一线程；daemon 线程不阻塞进程退出。"""

    daemon_threads = True


def main():
    harden_config()
    srv = _Server((HOST, PORT), Handler)
    srv.daemon_threads = True
    pl = load_plugins()
    log("jjtools v%s (protocol %d) listening on %s:%d  provider=%s  plugins=%d tools=%d"
        % (JJTOOLS_VERSION, PROTOCOL_VERSION, HOST, PORT,
           load_config().get("provider"), len(pl["manifests"]), len(pl["specs"])))
    srv.serve_forever()


if __name__ == "__main__":
    main()
