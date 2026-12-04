package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * 只读的「看世界」工具：必应搜索 + wttr.in 天气。
 *
 * 硬约束（刻意保守，宁可查不到也不乱跑）：
 *  - 只允许 https，且主机名必须在 WebFetchGuard.ALLOWED_HOSTS 里（防 SSRF 打本机 127.0.0.1:38999 桥）
 *  - 不跟随重定向（3xx 直接当失败），避免被跳到任意地址
 *  - 响应最多 512 KB、连接 4s / 读 6s
 *  - 同 query 结果缓存 10 分钟；每轮动作预算由 ReplyEngine 控制；每日总量走 prefs
 *  - 解析失败返回空字符串，绝不抛出到生成链路（必应改版不能让回复挂掉）
 *
 * 实测（Mi MIX 2S / 移动网络）：cn.bing.com 200/0.34s 可解析 10 条；
 * wttr.in 200/0.76s；百度结果靠 JS 渲染、DuckDuckGo/Brave/SearXNG 在国内超时，故不采用。
 */
final class WebTools {

    private static final String TAG = BridgeServer.TAG;


    private static final int MAX_RESULTS = 5;
    private static final int MAX_SNIPPET = 160;
    private static final int MAX_QUERY_CHARS = 120;
    private static final int MAX_CITY_CHARS = 40;

    /* ---------------- web_fetch：读网页正文 ---------------- */

    /** ToolRegistry 已把 maxChars 限在 "500"-"6000"，这里独立再夹一次，参数层被改也不会打穿。 */
    private static final int FETCH_MIN_CHARS = 500;
    private static final int FETCH_MAX_CHARS = 6_000;
    private static final int FETCH_DEFAULT_CHARS = 3_000;
    /** 缓存里最多留多少正文字符；单次请求再按 maxChars 裁。 */
    /** 手动跟随的重定向上限（不自动跟随，每一跳都重新过白名单）。 */
    private static final int FETCH_MAX_HOPS = 2;

    private static final long CACHE_TTL_MS = 10 * 60_000L;
    private static final int CACHE_MAX = 32;


    private static final String KEY_ENABLED = "wechat_web_on";
    /** 天气源：open-meteo（默认，免 key）/ wttr（免 key，英文为主）。 */
    private static final String KEY_WX_PROVIDER = "wechat_weather_provider";
    private static final String KEY_DAILY = "wechat_web_daily";
    private static final String KEY_DAY_STATE = "wechat_web_day";

    private static final Pattern BLOCK_START = Pattern.compile("<li class=\"b_algo\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_A = Pattern.compile(
            "<h2[^>]*>\\s*<a[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PARA = Pattern.compile("<p[^>]*>(.*?)</p>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /* ---- web_fetch 正文提取：先去噪声块，再把块级标签当换行 ---- */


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

    private WebTools() {}

    static boolean enabled(SharedPreferences prefs) {
        return prefs == null || prefs.getBoolean(KEY_ENABLED, true);
    }

    /** 当日剩余次数；-1 表示不限（配额 <= 0）。 */
    static int remainingToday(SharedPreferences prefs) {
        if (prefs == null) return -1;
        int daily = prefs.getInt(KEY_DAILY, 200);
        if (daily <= 0) return -1;
        String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        String state = prefs.getString(KEY_DAY_STATE, "");
        int used = 0;
        if (state.startsWith(today + ":")) {
            try { used = Integer.parseInt(state.substring(today.length() + 1)); }
            catch (NumberFormatException ignored) { used = 0; }
        }
        return Math.max(0, daily - used);
    }

    /** 记一次消耗；返回 false 表示已超当日配额。 */
    static boolean consume(SharedPreferences prefs) {
        if (prefs == null) return true;
        int daily = prefs.getInt(KEY_DAILY, 200);
        if (daily <= 0) return true;
        synchronized (WebTools.class) {
            String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
            String state = prefs.getString(KEY_DAY_STATE, "");
            int used = 0;
            if (state.startsWith(today + ":")) {
                try { used = Integer.parseInt(state.substring(today.length() + 1)); }
                catch (NumberFormatException ignored) { used = 0; }
            }
            if (used >= daily) return false;
            prefs.edit().putString(KEY_DAY_STATE, today + ":" + (used + 1)).apply();
            return true;
        }
    }

    /** 必应搜索，返回给模型看的纯文本。失败返回空串。 */
    static String search(String query) {
        if (query == null) return "";
        String q = query.trim();
        if (q.isEmpty() || q.length() > MAX_QUERY_CHARS) return "";
        String cached = cached("S|" + q);
        if (cached != null) return cached;
        try {
            String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(q, "UTF-8")
                    + "&ensearch=0&FORM=BEZHOM";
            String html = WebHttp.httpGet(url);
            if (html == null || html.isEmpty()) return "";
            String out = parseBing(html, q);
            if (!out.isEmpty()) remember("S|" + q, out);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "web_search_fail " + t.getClass().getSimpleName());
            return "";
        }
    }

    /** 天气，城市名可为中文或英文。失败返回空串。 */
    static String weather(String city) {
        return weather(city, null);
    }

    /**
     * 天气：按设置选源。和风（QWeather）需要 key，失败或未配置时回退 wttr.in。
     * 结果按「源 + 城市」缓存，避免切换配置后命中旧源的结果。
     */
    static String weather(String city, android.content.SharedPreferences prefs) {
        if (city == null) return "";
        String c = city.trim();
        if (c.isEmpty() || c.length() > MAX_CITY_CHARS) return "";
        String provider = prefs == null ? "open-meteo" : prefs.getString(KEY_WX_PROVIDER, "open-meteo");
        boolean meteo = !"wttr".equals(provider);
        String cacheKey = (meteo ? "M|" : "W|") + c;
        String cached = cached(cacheKey);
        if (cached != null) return cached;
        if (meteo) {
            String out = weatherOpenMeteo(c);
            if (!out.isEmpty()) {
                remember(cacheKey, out);
                return out;
            }
            Log.w(TAG, "weather_openmeteo_fallback city=" + c);
        }
        try {
            String url = "https://wttr.in/" + URLEncoder.encode(c, "UTF-8")
                    + "?format=j1&lang=zh";
            String body = WebHttp.httpGet(url);
            String out = parseWeather(body, c);
            if (!out.isEmpty()) remember(cacheKey, out);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "weather_fail " + t.getClass().getSimpleName());
            return "";
        }
    }

    /** Open-Meteo：geocoding → forecast；慢线路用长超时，失败重试一次。 */
    private static String weatherOpenMeteo(String city) {
        String out = weatherOpenMeteoOnce(city);
        if (out.isEmpty()) {
            Log.w(TAG, "weather_openmeteo_retry city=" + city);
            out = weatherOpenMeteoOnce(city);
        }
        return out;
    }

    private static String weatherOpenMeteoOnce(String city) {
        try {
            String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name="
                    + URLEncoder.encode(city, "UTF-8") + "&count=1&language=zh&format=json";
            String geoBody = WebHttp.httpGetSlow(geoUrl);
            if (geoBody == null) return "";
            JSONArray results = new JSONObject(geoBody).optJSONArray("results");
            if (results == null || results.length() == 0) return "";
            JSONObject loc = results.getJSONObject(0);
            String name = loc.optString("name", city);
            double lat = loc.optDouble("latitude", Double.NaN);
            double lon = loc.optDouble("longitude", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)) return "";
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon
                    + "&current=temperature_2m,apparent_temperature,weather_code"
                    + "&daily=temperature_2m_max,temperature_2m_min"
                    + "&timezone=auto&forecast_days=1";
            String body = WebHttp.httpGetSlow(url);
            if (body == null) return "";
            JSONObject root = new JSONObject(body);
            JSONObject cur = root.optJSONObject("current");
            if (cur == null) return "";
            StringBuilder sb = new StringBuilder();
            sb.append(name).append("：").append(wmoZh(cur.optInt("weather_code", -1)));
            double t = cur.optDouble("temperature_2m", Double.NaN);
            if (!Double.isNaN(t)) sb.append("，").append(Math.round(t)).append("℃");
            double feels = cur.optDouble("apparent_temperature", Double.NaN);
            if (!Double.isNaN(feels)) sb.append("（体感 ").append(Math.round(feels)).append("℃）");
            JSONObject daily = root.optJSONObject("daily");
            if (daily != null) {
                JSONArray max = daily.optJSONArray("temperature_2m_max");
                JSONArray min = daily.optJSONArray("temperature_2m_min");
                if (max != null && min != null && max.length() > 0 && min.length() > 0) {
                    sb.append("；今日 ").append(Math.round(min.optDouble(0)))
                            .append("~").append(Math.round(max.optDouble(0))).append("℃");
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "weather_openmeteo_fail " + t.getClass().getSimpleName());
            return "";
        }
    }

    /** WMO 天气代码转中文。 */
    private static String wmoZh(int code) {
        if (code == 0) return "晴";
        if (code == 1) return "大部晴朗";
        if (code == 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 57) return "毛毛雨";
        if (code >= 61 && code <= 67) return "雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code == 85 || code == 86) return "阵雪";
        if (code >= 95) return "雷暴";
        return "未知";
    }

    private static String parseWeather(String body, String city) {
        if (body == null || body.isEmpty()) return "";
        try {
            JSONObject root = new JSONObject(body);
            JSONArray cur = root.optJSONArray("current_condition");
            if (cur == null || cur.length() == 0) return "";
            JSONObject c0 = cur.getJSONObject(0);
            StringBuilder sb = new StringBuilder();
            sb.append(city).append(" 当前 ").append(desc(c0)).append(' ');
            sb.append(c0.optString("temp_C", "?")).append("°C");
            String feel = c0.optString("FeelsLikeC", "");
            if (!feel.isEmpty() && !feel.equals(c0.optString("temp_C", ""))) {
                sb.append("（体感 ").append(feel).append("°C）");
            }
            String hum = c0.optString("humidity", "");
            if (!hum.isEmpty()) sb.append("，湿度 ").append(hum).append('%');
            JSONArray days = root.optJSONArray("weather");
            if (days != null && days.length() > 0) {
                JSONObject d0 = days.getJSONObject(0);
                String mx = d0.optString("maxtempC", "");
                String mn = d0.optString("mintempC", "");
                if (!mx.isEmpty() && !mn.isEmpty()) {
                    sb.append("；今日 ").append(mn).append('~').append(mx).append("°C");
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** wttr.in 的 lang_zh 常常还是英文，按 weatherCode 兜一层中文。 */
    private static final Map<String, String> CODE_ZH = new LinkedHashMap<>();
    static {
        CODE_ZH.put("113", "晴");
        CODE_ZH.put("116", "多云");
        CODE_ZH.put("119", "阴");
        CODE_ZH.put("122", "阴天");
        CODE_ZH.put("143", "薄雾");
        CODE_ZH.put("176", "零星小雨");
        CODE_ZH.put("179", "零星小雪");
        CODE_ZH.put("182", "零星雨夹雪");
        CODE_ZH.put("185", "零星冻雨");
        CODE_ZH.put("200", "雷阵雨");
        CODE_ZH.put("227", "吹雪");
        CODE_ZH.put("230", "暴风雪");
        CODE_ZH.put("248", "雾");
        CODE_ZH.put("260", "冻雾");
        CODE_ZH.put("263", "零星毛毛雨");
        CODE_ZH.put("266", "毛毛雨");
        CODE_ZH.put("281", "冻毛毛雨");
        CODE_ZH.put("284", "强冻毛毛雨");
        CODE_ZH.put("293", "小雨");
        CODE_ZH.put("296", "小雨");
        CODE_ZH.put("299", "间歇中雨");
        CODE_ZH.put("302", "中雨");
        CODE_ZH.put("305", "间歇大雨");
        CODE_ZH.put("308", "大雨");
        CODE_ZH.put("311", "小冻雨");
        CODE_ZH.put("314", "中到大冻雨");
        CODE_ZH.put("317", "小雨夹雪");
        CODE_ZH.put("320", "中雨夹雪");
        CODE_ZH.put("323", "小雪");
        CODE_ZH.put("326", "小雪");
        CODE_ZH.put("329", "中雪");
        CODE_ZH.put("332", "中雪");
        CODE_ZH.put("335", "大雪");
        CODE_ZH.put("338", "暴雪");
        CODE_ZH.put("350", "冰粒");
        CODE_ZH.put("353", "小阵雨");
        CODE_ZH.put("356", "阵雨");
        CODE_ZH.put("359", "暴雨");
        CODE_ZH.put("362", "小阵雪");
        CODE_ZH.put("365", "阵雪");
        CODE_ZH.put("368", "小阵雪");
        CODE_ZH.put("371", "大阵雪");
        CODE_ZH.put("374", "小冰粒");
        CODE_ZH.put("377", "冰粒");
        CODE_ZH.put("386", "雷阵雨");
        CODE_ZH.put("389", "强雷阵雨");
        CODE_ZH.put("392", "雷雪");
        CODE_ZH.put("395", "强雷雪");
    }

    private static String desc(JSONObject condition) {
        String code = condition.optString("weatherCode", "");
        String byCode = CODE_ZH.get(code);
        if (byCode != null) return byCode;
        JSONObject local = condition.optJSONObject("lang_zh");
        if (local == null) {
            JSONArray arr = condition.optJSONArray("lang_zh");
            if (arr != null && arr.length() > 0) {
                String v = arr.optJSONObject(0) == null ? "" : arr.optJSONObject(0).optString("value", "");
                if (!v.isEmpty()) return v;
            }
        } else {
            String v = local.optString("value", "");
            if (!v.isEmpty()) return v;
        }
        JSONArray d = condition.optJSONArray("weatherDesc");
        if (d != null && d.length() > 0 && d.optJSONObject(0) != null) {
            String v = d.optJSONObject(0).optString("value", "");
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static String parseBing(String html, String query) {
        if (html == null) return "";
        // 只从 b_results 之后开始找，避免命中 <style> 里的选择器
        int head = html.indexOf("id=\"b_results\"");
        String body = head > 0 ? html.substring(head) : html;
        List<String> blocks = new ArrayList<>();
        Matcher m = BLOCK_START.matcher(body);
        List<Integer> starts = new ArrayList<>();
        while (m.find()) starts.add(m.start());
        for (int i = 0; i < starts.size() && blocks.size() < MAX_RESULTS; i++) {
            int from = starts.get(i);
            int to = i + 1 < starts.size() ? starts.get(i + 1) : Math.min(body.length(), from + 12_000);
            blocks.add(body.substring(from, to));
        }
        if (blocks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("搜索「").append(query).append("」结果：\n");
        int n = 0;
        for (String b : blocks) {
            Matcher hm = H2_A.matcher(b);
            if (!hm.find()) continue;
            String url = HtmlTextOps.safe(hm.group(1));
            String title = HtmlTextOps.text(hm.group(2));
            if (title.isEmpty()) continue;
            n++;
            sb.append(n).append(". ").append(title).append('\n');
            sb.append("   ").append(WebHttp.host(url)).append('\n');
            Matcher pm = PARA.matcher(b);
            if (pm.find()) {
                String snip = HtmlTextOps.text(pm.group(1));
                if (!snip.isEmpty()) sb.append("   ").append(HtmlTextOps.cut(snip, MAX_SNIPPET)).append('\n');
            }
        }
        if (n == 0) return "";
        sb.append("（共 ").append(n).append(" 条）");
        return sb.toString();
    }

    private static String cached(String key) {
        synchronized (CACHE) {
            CacheEntry e = CACHE.get(key);
            if (e == null) return null;
            if (System.currentTimeMillis() - e.at > CACHE_TTL_MS) {
                CACHE.remove(key);
                return null;
            }
            return e.value;
        }
    }

    private static void remember(String key, String value) {
        synchronized (CACHE) {
            CACHE.put(key, new CacheEntry(value, System.currentTimeMillis()));
        }
    }

    /* ========================= web_fetch ========================= */

    private static final String FETCH_ACCEPT =
            "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8";


    /**
     * 读一个公网 https 页面的正文，返回给模型看的纯文本。
     *
     * 入参是 ToolRegistry 打包好的 {@code "url=...\tmaxChars=..."}；也兼容直接传裸 URL
     * （单测 / 内部直调用），此时 maxChars 取默认 3000。
     *
     * 失败一律返回空串，绝不抛到生成链路（和 search/weather 同一约定）。
     * 每日额度由调用方用 {@link #consume(SharedPreferences)} 扣，这里不重复计数。
     */
    static String fetch(String packedArgs) {
        String url;
        int max = FETCH_DEFAULT_CHARS;
        try {
            Map<String, String> args = ToolSpec.unpack(packedArgs);
            if (args != null && args.containsKey("url")) {
                url = HtmlTextOps.safe(args.get("url"));
                max = clampChars(args.get("maxChars"));
            } else {
                url = HtmlTextOps.safe(packedArgs);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "web_fetch_badargs " + e.getClass().getSimpleName());
            return "";
        }
        if (!WebFetchGuard.urlOk(url)) {
            Log.i(TAG, "web_fetch_badurl len=" + url.length());
            return "";
        }

        String cachedText = cached("F|" + url);
        if (cachedText != null) return render(url, cachedText, max);

        String current = url;
        String html = null;
        try {
            for (int hop = 0; hop <= FETCH_MAX_HOPS; hop++) {
                WebHttp.HttpResult r = WebHttp.httpRequest(current, FETCH_ACCEPT, false);
                if (r == null) {                       // 白名单 / DNS 层直接拒
                    Log.i(TAG, "web_fetch_blocked host=" + WebHttp.host(current));
                    return "";
                }
                if (r.code == 200) {
                    html = r.body == null ? "" : WebHttp.decode(r.body, r.contentType);
                    break;
                }
                String next = r.location == null ? "" : r.location.trim();
                if (r.code >= 300 && r.code < 400 && !next.isEmpty()) {
                    String resolved = WebHttp.resolve(current, next);
                    if (resolved == null) {
                        Log.i(TAG, "web_fetch_bad_redirect");
                        return "";
                    }
                    current = resolved;                // 下一跳重新过白名单，不自动跟随
                    continue;
                }
                Log.i(TAG, "web_fetch_http code=" + r.code + " host=" + WebHttp.host(current));
                return "";
            }
        } catch (Throwable t) {
            Log.w(TAG, "web_fetch_fail " + t.getClass().getSimpleName());
            return "";
        }
        if (html == null) {
            Log.i(TAG, "web_fetch_hop_limit host=" + WebHttp.host(current));
            return "";
        }

        String text;
        String head = html.trim();
        if (!head.startsWith("<")) {
            text = HtmlTextOps.cutSafe(head, HtmlTextOps.FETCH_CACHE_CHARS);    // JSON / 纯文本（少数站点直出）
        } else {
            String title = HtmlTextOps.titleOf(html);
            String body = HtmlTextOps.extractText(html);
            text = title.isEmpty() ? body
                    : (body.isEmpty() ? title : title + "\n\n" + body);
        }
        if (text.isEmpty()) {
            Log.i(TAG, "web_fetch_empty host=" + WebHttp.host(current));
            return "";
        }

        String kept = HtmlTextOps.cutSafe(text, HtmlTextOps.FETCH_CACHE_CHARS);
        remember("F|" + url, kept);
        if (!current.equals(url)) remember("F|" + current, kept);
        Log.i(TAG, "web_fetch_ok host=" + WebHttp.host(current) + " chars=" + kept.length()
                + " max=" + max + " redirect=" + !current.equals(url));
        return render(current, kept, max);
    }

    /** maxChars 兜底：非数字 / 越界都退回默认值，不让模型的小数点把请求打穿。 */
    private static int clampChars(String raw) {
        if (raw == null) return FETCH_DEFAULT_CHARS;
        int v;
        try {
            v = Integer.parseInt(raw.trim());
        } catch (RuntimeException e) {
            return FETCH_DEFAULT_CHARS;
        }
        if (v < FETCH_MIN_CHARS) return FETCH_MIN_CHARS;
        if (v > FETCH_MAX_CHARS) return FETCH_MAX_CHARS;
        return v;
    }

    private static String render(String url, String text, int max) {
        String t = HtmlTextOps.cutSafe(text, max);
        StringBuilder sb = new StringBuilder(t.length() + 64);
        sb.append("来源：").append(WebHttp.host(url)).append('\n');
        sb.append("----\n");
        sb.append(t);
        if (t.length() < text.length()) {
            sb.append("\n（已按 maxChars=").append(max).append(" 截断，需要更多可用更大的 maxChars 再读一次）");
        }
        return sb.toString();
    }

}
