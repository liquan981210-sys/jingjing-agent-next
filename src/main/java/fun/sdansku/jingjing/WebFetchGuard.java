package fun.sdansku.jingjing;

import android.util.Log;

import java.net.InetAddress;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出网安全边界：白名单主机、URL 形态校验、DNS 解析结果复核。
 *
 * 从 {@link WebTools} 拆出来是因为这三件事共同守一条线——**不能让模型把请求打到本机或内网**。
 * 主机的硬白名单（搜索源与天气源）也放在这里，改白名单等于改安全边界，集中在一处便于审。
 */
final class WebFetchGuard {
    /** 日志标签，与联网工具保持一致。 */
    private static final String TAG = BridgeServer.TAG;

    /** 唯一的出网白名单：搜索源与天气源。改这里等于改安全边界。 */
    static final Map<String, Boolean> ALLOWED_HOSTS = new LinkedHashMap<>();
    static {
        ALLOWED_HOSTS.put("cn.bing.com", Boolean.TRUE);
        ALLOWED_HOSTS.put("www.bing.com", Boolean.TRUE);
        ALLOWED_HOSTS.put("wttr.in", Boolean.TRUE);
        ALLOWED_HOSTS.put("api.open-meteo.com", Boolean.TRUE);
        ALLOWED_HOSTS.put("geocoding-api.open-meteo.com", Boolean.TRUE);
    }

        static final int FETCH_MAX_URL_CHARS = 2_000;
        static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");

    /** 工具类不创建实例。 */
    private WebFetchGuard() {}

    /** URL 层校验：只要 https、≤2000 字符、无空白与控制字符。host 校验在 httpRequest 里。 */
    static boolean urlOk(String url) {
        if (url == null) return false;
        if (url.isEmpty() || url.length() > FETCH_MAX_URL_CHARS) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c == 0x7F) return false;
        }
        if (!url.regionMatches(true, 0, "https://", 0, 8)) return false;
        try {
            URL u = new URL(url);
            String h = u.getHost();
            return "https".equalsIgnoreCase(u.getProtocol()) && h != null && !h.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * web_fetch 的主机策略：公网 https 可读，本机/内网/保留段一律拒。
     *
     * 注意与 ALLOWED_HOSTS 的分工：ALLOWED_HOSTS 是 search/weather 的封闭白名单（strictHost），
     * 这里只做「不是内网」的黑名单 + DNS 复核，否则读网页这件事没法用。
     */
    static boolean fetchHostAllowed(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.isEmpty() || h.length() > 253) return false;
        if (ALLOWED_HOSTS.containsKey(h)) return true;
        if (h.equals("localhost") || h.endsWith(".localhost") || h.endsWith(".local")
                || h.endsWith(".internal") || h.endsWith(".intranet") || h.endsWith(".lan")
                || h.endsWith(".home.arpa") || h.endsWith(".test") || h.endsWith(".invalid")) {
            return false;
        }
        if (h.indexOf(':') >= 0 || h.startsWith("[")) return false;   // IPv6 字面量一律不放行
        Matcher m = IPV4.matcher(h);
        if (m.matches()) {
            int a = num(m.group(1)), b = num(m.group(2)), c = num(m.group(3));
            if (a < 0 || b < 0 || c < 0) return false;
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false;
            if (a == 169 && b == 254) return false;                   // link-local / 云元数据
            if (a == 172 && b >= 16 && b <= 31) return false;
            if (a == 192 && b == 168) return false;
            if (a == 100 && b >= 64 && b <= 127) return false;         // CGNAT
            if (a == 198 && (b == 18 || b == 19)) return false;
            return true;
        }
        return h.indexOf('.') >= 0;                                   // 单标签主机名＝内网写法
    }

    static int num(String s) {
        try { return Integer.parseInt(s); }
        catch (RuntimeException e) { return -1; }
    }

    /** DNS 层二次防线：解析结果里只要有一个本机/内网地址就拒（挡 127.0.0.1:38999 的桥与部分 rebinding）。 */
    static boolean resolvesPublic(String host) {
        try {
            java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
            if (all == null || all.length == 0) return false;
            for (java.net.InetAddress a : all) {
                if (a == null) return false;
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isSiteLocalAddress() || a.isMulticastAddress()) {
                    return false;
                }
                byte[] ip = a.getAddress();
                if (ip == null || ip.length == 0) return false;
                if (ip.length == 16 && (ip[0] & 0xFE) == 0xFC) return false;   // fc00::/7 ULA
                if (ip.length == 4) {
                    int a0 = ip[0] & 0xFF, a1 = ip[1] & 0xFF;
                    if (a0 == 0 || a0 == 10 || a0 == 127) return false;
                    if (a0 == 169 && a1 == 254) return false;
                    if (a0 == 172 && a1 >= 16 && a1 <= 31) return false;
                    if (a0 == 192 && a1 == 168) return false;
                    if (a0 == 100 && a1 >= 64 && a1 <= 127) return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;                                              // 解析不出来就当不可读
        }
    }

}
