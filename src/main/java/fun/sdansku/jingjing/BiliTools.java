package fun.sdansku.jingjing;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * 只读的 B 站视频信息工具（bili_video）。
 *
 * 硬约束（和 WebTools 同一套约定）：
 *  - 只允许 https + 固定主机 api.bilibili.com（防 SSRF 打本机 127.0.0.1:38999 桥）
 *  - 不跟随重定向（3xx 当失败）、不带 cookie、不带 Referer，纯匿名只读
 *  - 连接 8s / 读 12s，响应最多 512 KB
 *  - 同一个 bvid 结果缓存 10 分钟；解析或网络失败一律返回空串，绝不抛到生成链路
 *  - 参数错误返回中文提示串（这类错误是模型能看懂并自己纠正的，不能吞成空串）
 *
 * 实测：CN 移动网络 api.bilibili.com/x/web-interface/view 200 约 0.2~0.6s，
 * 无 UA 时部分节点返回 412（风控），带 MicroMessenger UA 稳定 200。
 */
final class BiliTools {

    private static final String TAG = BridgeServer.TAG;

    /** 唯一出网主机。改这里等于改安全边界。 */
    private static final String HOST = "api.bilibili.com";
    /** 字幕 JSON 实际放在 hdslb 的字幕 CDN 上，只对它单独放行。 */
    private static final String SUB_HOST = "aisubtitle.hdslb.com";
    private static final String PLAYER_API = "https://api.bilibili.com/x/player/v2?bvid=";
    /** 字幕正文最多取这么多字，再由 maxChars 统一裁。 */
    private static final int SUBTITLE_MAX = 6000;
    private static final String VIEW_API = "https://api.bilibili.com/x/web-interface/view?bvid=";

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_BYTES = 512 * 1024;

    private static final int MIN_CHARS = 300;
    private static final int MAX_CHARS = 6_000;
    private static final int DEFAULT_CHARS = 2_000;
    /** 简介单独再夹一次，避免一条长简介把标题/UP 主/数据挤掉。 */
    private static final int MAX_DESC_CHARS = 400;
    private static final int MAX_BVID_CHARS = 16;

    private static final long CACHE_TTL_MS = 10 * 60_000L;
    private static final int CACHE_MAX = 24;

    /** 微信内置浏览器指纹：B 站风控对裸 Java UA 会回 412。 */
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 12; Mi MIX 2S Build/SKQ1.211103.001) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 "
            + "Chrome/131.0.0.0 Mobile Safari/537.36 "
            + "MicroMessenger/8.0.79(0x28005032) WeChat/arm64 Weixin NetType/WIFI Language/zh_CN";

    private static final Pattern BVID_PATTERN = Pattern.compile("^BV[0-9A-Za-z]{10}$");

    private static final String ACCEPT = "application/json,text/plain,*/*;q=0.8";

    private static final String MSG_NO_BVID =
            "参数不对：缺少 bvid。bvid 是 BV 开头 12 位视频号，比如 bvid=BV1xx411c7mD。";
    private static final String MSG_BAD_BVID =
            "参数不对：bvid 必须是 BV 开头 12 位（BV + 10 位字母数字），比如 BV1xx411c7mD。";
    private static final String MSG_BAD_FORMAT =
            "参数不对：参数应形如 bvid=BV1xx411c7mD\\tmaxChars=2000（制表符分隔）。";
    private static final String MSG_BAD_MAX =
            "参数不对：maxChars 需要是数字，范围 300~6000。";

    private static final class CacheEntry {
        final String value;
        final long at;
        CacheEntry(String value, long at) { this.value = value; this.at = at; }
    }

    private static final LinkedHashMap<String, CacheEntry> CACHE =
            new LinkedHashMap<String, CacheEntry>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > CACHE_MAX;
                }
            };

    private BiliTools() {}

    /* ============================ 入口 ============================ */

    /**
     * 入参是 ToolRegistry 打包好的 {@code "bvid=...\tmaxChars=..."}；
     * 也兼容直接传裸 bvid（单测 / 内部直调），此时 maxChars 取默认 2000。
     *
     * 返回给模型看的纯文本。网络/解析/风控失败返回空串（同 WebTools 约定）。
     */
    static String video(String packedArgs) {
        String bvid;
        int max;

        String raw = packedArgs == null ? "" : packedArgs.trim();
        if (raw.isEmpty()) return MSG_NO_BVID;

        try {
            Map<String, String> args = ToolSpec.unpack(raw);
            if (args == null || args.isEmpty()) {
                // 打包格式解不出来：可能是裸 bvid 直调
                if (raw.indexOf('=') < 0 && raw.length() <= MAX_BVID_CHARS) {
                    bvid = raw;
                    max = DEFAULT_CHARS;
                } else {
                    return MSG_BAD_FORMAT;
                }
            } else {
                if (!args.containsKey("bvid")) return MSG_NO_BVID;
                bvid = safe(args.get("bvid"));
                max = clampChars(args.get("maxChars"));
                for (String key : args.keySet()) {
                    if (!"bvid".equals(key) && !"maxChars".equals(key)) {
                        Log.i(TAG, "bili_video_extra_arg " + key);
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "bili_video_badargs " + e.getClass().getSimpleName());
            return MSG_BAD_FORMAT;
        }

        if (max < 0) return MSG_BAD_MAX;
        if (bvid.isEmpty()) return MSG_NO_BVID;
        if (bvid.length() > MAX_BVID_CHARS || !BVID_PATTERN.matcher(bvid).matches()) {
            Log.i(TAG, "bili_video_bad_bvid len=" + bvid.length());
            return MSG_BAD_BVID;
        }

        String cached = cached(bvid);
        if (cached != null) return cut(cached, max);

        String body;
        try {
            body = httpGet(VIEW_API + bvid);
        } catch (Throwable t) {
            Log.w(TAG, "bili_video_fail " + t.getClass().getSimpleName());
            return "";
        }
        if (body == null || body.isEmpty()) return "";

        String text;
        try {
            text = parse(body, bvid);
        } catch (Throwable t) {
            Log.w(TAG, "bili_video_parse_fail " + t.getClass().getSimpleName());
            return "";
        }
        if (text == null || text.isEmpty()) return "";

        // 字幕：未登录时 player/v2 多半返回空列表，那就诚实说没有
        String sub = null;
        try {
            sub = fetchSubtitle(bvid, body);
        } catch (Throwable t) {
            Log.i(TAG, "bili_subtitle_fail " + t.getClass().getSimpleName());
        }
        text = appendSubtitle(text, sub);
        remember(bvid, text);
        Log.i(TAG, "bili_video_ok bvid=" + bvid + " chars=" + text.length() + " max=" + max
                + " sub=" + (sub != null));
        return cut(text, max);
    }

    /* ============================ 解析 ============================ */

    private static String parse(String body, String bvid) throws Exception {
        JSONObject root = new JSONObject(body);
        int code = root.optInt("code", -1);
        if (code != 0) {
            Log.i(TAG, "bili_video_api code=" + code
                    + " msg=" + safe(root.optString("message")));
            return "";
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            Log.i(TAG, "bili_video_api_no_data");
            return "";
        }

        String title = collapse(safe(data.optString("title")));
        if (title.isEmpty()) title = "(无标题)";

        String up = "";
        JSONObject owner = data.optJSONObject("owner");
        if (owner != null) up = collapse(safe(owner.optString("name")));

        long pubdate = data.optLong("pubdate", 0L);
        long duration = data.optLong("duration", 0L);
        String desc = cut(stripTags(collapse(safe(data.optString("desc")))), MAX_DESC_CHARS);

        /** 分P数：优先 videos 计数，缺失时退回 pages 数组长度。 */
        int pages = (int) data.optLong("videos", 0L);
        if (pages <= 0) {
            JSONArray arr = data.optJSONArray("pages");
            pages = arr == null ? 1 : Math.max(1, arr.length());
        }

        StringBuilder sb = new StringBuilder(768);
        sb.append("B 站视频 ").append(bvid).append('\n');
        sb.append("标题：").append(title).append('\n');
        if (!up.isEmpty()) sb.append("UP主：").append(up).append('\n');
        if (pubdate > 0) sb.append("发布：").append(fmtDate(pubdate)).append('\n');
        if (duration > 0) sb.append("时长：").append(fmtDuration(duration)).append('\n');
        if (pages > 1) sb.append("分P：").append(pages).append('\n');

        JSONObject stat = data.optJSONObject("stat");
        if (stat != null) {
            StringBuilder line = new StringBuilder(96);
            line.append("数据：播放 ").append(fmtCount(stat.optLong("view", 0L)));
            long danmaku = stat.optLong("danmaku", 0L);
            if (danmaku > 0) line.append(" · 弹幕 ").append(fmtCount(danmaku));
            long like = stat.optLong("like", 0L);
            if (like > 0) line.append(" · 点赞 ").append(fmtCount(like));
            long coin = stat.optLong("coin", 0L);
            if (coin > 0) line.append(" · 投币 ").append(fmtCount(coin));
            long fav = stat.optLong("favorite", 0L);
            if (fav > 0) line.append(" · 收藏 ").append(fmtCount(fav));
            long reply = stat.optLong("reply", 0L);
            if (reply > 0) line.append(" · 评论 ").append(fmtCount(reply));
            long share = stat.optLong("share", 0L);
            if (share > 0) line.append(" · 转发 ").append(fmtCount(share));
            sb.append(line).append('\n');
        }

        if (!desc.isEmpty()) sb.append("简介：").append(desc).append('\n');
        sb.append("链接：https://www.bilibili.com/video/").append(bvid);
        return sb.toString();
    }

    private static String fmtDate(long seconds) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            return f.format(new Date(seconds * 1000L));
        } catch (Throwable t) {
            return "";
        }
    }

    private static String fmtDuration(long seconds) {
        if (seconds < 0) seconds = 0;
        long h = seconds / 3600L;
        long m = (seconds % 3600L) / 60L;
        long s = seconds % 60L;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** 播放量按中文习惯压缩：12345 → 1.2万，123456789 → 1.2亿。 */
    private static String fmtCount(long n) {
        if (n < 0) n = 0;
        if (n < 10_000L) return Long.toString(n);
        if (n < 100_000_000L) return String.format(Locale.US, "%.1f万", n / 10_000.0);
        return String.format(Locale.US, "%.1f亿", n / 100_000_000.0);
    }

    /* ============================ 出网 ============================ */

    /** 唯一的出网口：固定主机 + 不跟随重定向 + identity 编码。失败返回 null。 */
    /** 拼接字幕段：有就接在正文后面，没有就说明原因。 */
    static String appendSubtitle(String base, String subtitle) {
        if (subtitle == null || subtitle.trim().isEmpty()) {
            return base + "\n----\n字幕：无（该视频没有公开字幕或需要登录）";
        }
        return base + "\n----\n字幕（" + subtitle.length() + " 字）：\n" + subtitle.trim();
    }

    /**
     * 取视频第一条中文字幕的正文；取不到返回 null。
     * 接口是 player/v2（未登录通常没有 subtitles），字幕 JSON 在 hdslb CDN。
     */
    static String fetchSubtitle(String bvid, String viewBody) throws Exception {
        long cid = 0L;
        try {
            JSONObject data = new JSONObject(viewBody).optJSONObject("data");
            JSONArray pages = data == null ? null : data.optJSONArray("pages");
            if (pages != null && pages.length() > 0) cid = pages.optJSONObject(0).optLong("cid", 0L);
        } catch (RuntimeException ignored) {}
        if (cid <= 0L) return null;
        String body = httpGetHost(PLAYER_API + bvid + "&cid=" + cid, HOST);
        if (body == null || body.isEmpty()) return null;
        String url = pickSubtitleUrl(body);
        if (url == null) return null;
        if (url.startsWith("//")) url = "https:" + url;
        String subJson = httpGetHost(url, SUB_HOST);
        if (subJson == null || subJson.isEmpty()) return null;
        return subtitleToText(new JSONObject(subJson), SUBTITLE_MAX);
    }

    /** 从 player/v2 的回包里挑字幕 URL：优先中文（zh / zh-CN / zh-Hans），否则第一条。 */
    static String pickSubtitleUrl(String playerBody) {
        try {
            JSONObject data = new JSONObject(playerBody).optJSONObject("data");
            JSONObject sub = data == null ? null : data.optJSONObject("subtitle");
            JSONArray list = sub == null ? null : sub.optJSONArray("subtitles");
            if (list == null || list.length() == 0) return null;
            String first = null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                String u = o.optString("subtitle_url", "");
                if (u.isEmpty()) continue;
                if (first == null) first = u;
                String lan = o.optString("lan", "").toLowerCase(Locale.ROOT);
                if (lan.startsWith("zh")) return u;
            }
            return first;
        } catch (Exception e) {
            return null;
        }
    }

    /** 字幕 JSON {body:[{from,to,content}]} → 每行一句，去掉时间轴。 */
    static String subtitleToText(JSONObject subJson, int maxChars) {
        JSONArray body = subJson.optJSONArray("body");
        if (body == null || body.length() == 0) return null;
        StringBuilder sb = new StringBuilder();
        String prev = "";
        for (int i = 0; i < body.length(); i++) {
            JSONObject line = body.optJSONObject(i);
            if (line == null) continue;
            String c = line.optString("content", "").trim();
            if (c.isEmpty() || c.equals(prev)) continue;   // 字幕常见连续重复行
            prev = c;
            sb.append(c).append('\n');
            if (sb.length() >= maxChars) { sb.append("…（字幕已截断）"); break; }
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? null : out;
    }

    /** httpGet 的多主机版：只接受给定主机名，其余规则同 httpGet。 */
    private static String httpGetHost(String rawUrl, String host) throws Exception {
        URL url = new URL(rawUrl);
        if (!"https".equalsIgnoreCase(url.getProtocol())) return null;
        if (url.getHost() == null || !url.getHost().equalsIgnoreCase(host)) return null;
        if (url.getUserInfo() != null) return null;
        return httpGetUrl(url);
    }

    private static String httpGet(String rawUrl) throws Exception {
        URL url = new URL(rawUrl);
        if (!"https".equalsIgnoreCase(url.getProtocol())) return null;
        if (!HOST.equalsIgnoreCase(url.getHost())) return null;
        if (url.getUserInfo() != null) return null;
        return httpGetUrl(url);
    }

    private static String httpGetUrl(URL url) throws Exception {
        if (url.getUserInfo() != null) return null;

        HttpsURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", ACCEPT);
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            // B 站部分 CDN 会无视协商硬压 gzip，HttpsURLConnection 不会自动解压
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Connection", "close");

            int code = conn.getResponseCode();
            if (code != 200) {
                Log.i(TAG, "bili_video_http code=" + code);
                return null;
            }
            in = conn.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8 * 1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) break;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    /* ============================ 工具函数 ============================ */

    private static String cached(String bvid) {
        synchronized (CACHE) {
            CacheEntry e = CACHE.get(bvid);
            if (e == null) return null;
            if (System.currentTimeMillis() - e.at > CACHE_TTL_MS) {
                CACHE.remove(bvid);
                return null;
            }
            return e.value;
        }
    }

    private static void remember(String bvid, String value) {
        synchronized (CACHE) {
            CACHE.put(bvid, new CacheEntry(value, System.currentTimeMillis()));
        }
    }

    /** maxChars：空/非数字给默认值，数字则夹到 [300, 6000]；返回 -1 表示显式给了非数字。 */
    private static int clampChars(String raw) {
        String v = safe(raw);
        if (v.isEmpty()) return DEFAULT_CHARS;
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return -1;
        }
        if (n < MIN_CHARS) return MIN_CHARS;
        if (n > MAX_CHARS) return MAX_CHARS;
        return n;
    }

    private static String cut(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        int end = max;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    /** 标题/UP 主/简介里的换行与连续空白压成单空格，方便模型按行读。 */
    private static String collapse(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || c == ' ' || c == '\u00a0' || c == '\u3000') {
                space = true;
                continue;
            }
            if (space && sb.length() > 0) sb.append(' ');
            space = false;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    /** 简介里偶尔带 <a> / <br> 之类，粗剥一层标签与常见实体。 */
    private static String stripTags(String s) {
        if (s == null || s.isEmpty() || s.indexOf('<') < 0 && s.indexOf('&') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        boolean inTag = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') { inTag = true; continue; }
            if (c == '>') { inTag = false; sb.append(' '); continue; }
            if (inTag) continue;
            if (c == '&') {
                int semi = s.indexOf(';', i);
                if (semi > i && semi - i <= 8) {
                    String name = s.substring(i + 1, semi).toLowerCase(Locale.ROOT);
                    String rep = null;
                    if ("amp".equals(name)) rep = "&";
                    else if ("lt".equals(name)) rep = "<";
                    else if ("gt".equals(name)) rep = ">";
                    else if ("quot".equals(name)) rep = "\"";
                    else if ("nbsp".equals(name)) rep = " ";
                    else if ("#39".equals(name) || "apos".equals(name)) rep = "'";
                    if (rep != null) { sb.append(rep); i = semi; continue; }
                }
            }
            sb.append(c);
        }
        return collapse(sb.toString());
    }
}