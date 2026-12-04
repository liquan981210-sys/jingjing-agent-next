package fun.sdansku.jingjing;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * 出网传输层：发起请求、跟随重定向、解压与解码正文。
 *
 * 从 {@link WebTools} 拆出来是因为这一层只回答「怎么把字节安全取回来」：
 * 每次都先过 {@link WebFetchGuard} 的主机与 DNS 校验，再手动跟随重定向（不自动跟随，
 * 每一跳重新校验），最后按响应头或嗅探结果解码。
 */
final class WebHttp {
    /** 日志标签，与联网工具保持一致。 */
    private static final String TAG = BridgeServer.TAG;

    static final int CONNECT_TIMEOUT_MS = 4_000;
    static final int READ_TIMEOUT_MS = 6_000;
    static final int MAX_BYTES = 512 * 1024;
    static final String DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

        /** head 里只有 title/meta，正文阶段整体丢掉；title 在丢之前单独取。 */
        static final Pattern META_CHARSET = Pattern.compile(
                "(?i)<meta[^>]+charset\\s*=\\s*[\"']?\\s*([a-z0-9_\\-]+)");
        static final Pattern HEADER_CHARSET = Pattern.compile(
                "(?i)charset\\s*=\\s*[\"']?\\s*([a-z0-9_\\-]+)");

    /** 工具类不创建实例。 */
    private WebHttp() {}

    static final class HttpResult {
        final int code;
        final String location;
        final byte[] body;
        final String contentType;
        HttpResult(int code, String location, byte[] body, String contentType) {
            this.code = code;
            this.location = location;
            this.body = body;
            this.contentType = contentType;
        }
    }

    static String host(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? url : h;
        } catch (Throwable t) {
            return url;
        }
    }

    static String resolve(String base, String location) {
        try {
            URL u = new URL(new URL(base), location);
            if (!"https".equalsIgnoreCase(u.getProtocol())) return null;
            return u.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按 Content-Type → meta charset → 试探解码的顺序定编码；中文站漏写 charset 时按乱码量选 GB18030。 */
    static String decode(byte[] raw, String contentType) {
        if (raw == null || raw.length == 0) return "";
        String cs = charsetOf(contentType);
        if (cs == null) cs = sniffCharset(raw);
        if (cs != null) {
            String s = decodeAs(raw, cs);
            if (s != null) return s;
        }
        String utf8 = decodeAs(raw, "UTF-8");
        String gb = decodeAs(raw, "GB18030");
        if (utf8 == null) return gb == null ? "" : gb;
        if (gb == null) return utf8;
        if (badCount(utf8) == 0) return utf8;
        return badCount(gb) < badCount(utf8) ? gb : utf8;
    }

    static String decodeAs(byte[] raw, String charset) {
        try { return new String(raw, charset); }
        catch (Throwable t) { return null; }
    }

    static int badCount(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\uFFFD') n++;
        return n;
    }

    static String charsetOf(String contentType) {
        if (contentType == null || contentType.isEmpty()) return null;
        Matcher m = HEADER_CHARSET.matcher(contentType);
        return m.find() ? m.group(1) : null;
    }

    static String sniffCharset(byte[] raw) {
        int n = Math.min(raw.length, 4096);
        if (n <= 0) return null;
        String head = new String(raw, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1);
        Matcher m = META_CHARSET.matcher(head);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 唯一的出网口。
     *
     * @param strictHost true＝只认 WebFetchGuard.ALLOWED_HOSTS（search/weather 的老行为，不额外做 DNS 解析）；
     *                   false＝走 {@link #fetchHostAllowed} 并复核 DNS 结果（web_fetch）。
     * @return null 表示被策略拒（调用方按「查不到」处理）；非 200 也返回 HttpResult 以便读 Location。
     */
    static HttpResult httpRequest(String rawUrl, String accept, boolean strictHost) throws Exception {
        return httpRequest(rawUrl, accept, strictHost, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    /** 慢线路（如 Open-Meteo 部分出口）用更长超时。 */
    static HttpResult httpRequest(String rawUrl, String accept, boolean strictHost,
                                  int connectMs, int readMs) throws Exception {
        URL url = new URL(rawUrl);
        if (!"https".equalsIgnoreCase(url.getProtocol())) return null;
        String host = url.getHost();
        if (host == null) return null;
        String h = host.toLowerCase(Locale.ROOT);
        boolean ok = strictHost ? WebFetchGuard.ALLOWED_HOSTS.containsKey(h) : WebFetchGuard.fetchHostAllowed(h);
        if (!ok || url.getUserInfo() != null) {
            Log.w(TAG, "web_blocked host=" + host);
            return null;
        }
        if (!strictHost && !WebFetchGuard.resolvesPublic(h)) {
            Log.w(TAG, "web_blocked dns=" + h);
            return null;
        }
        HttpsURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            conn.setRequestProperty("Accept", accept);
            // 部分 CDN 无视协商直接 gzip，HttpsURLConnection 不会自动解压：
            // 先要 identity，万一还是压了，下面按下发的 Content-Encoding 自己解一层。
            conn.setRequestProperty("Accept-Encoding", "identity");
            int code = conn.getResponseCode();
            String location = conn.getHeaderField("Location");
            String ctype = conn.getContentType();
            if (code != 200) {
                Log.i(TAG, "web_http host=" + h + " code=" + code);
                return new HttpResult(code, location, null, ctype);
            }
            in = wrapDecoding(conn.getInputStream(), conn.getHeaderField("Content-Encoding"));
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8 * 1024];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) break;
                out.write(buf, 0, n);
            }
            return new HttpResult(code, location, out.toByteArray(), ctype);
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    /** 服务器硬压 gzip/deflate 时自己解一层；解不了就原样读，宁可少字也不抛。 */
    static InputStream wrapDecoding(InputStream raw, String contentEncoding) {
        if (raw == null || contentEncoding == null) return raw;
        String enc = contentEncoding.toLowerCase(Locale.ROOT);
        try {
            if (enc.contains("gzip")) return new java.util.zip.GZIPInputStream(raw);
            if (enc.contains("deflate")) return new java.util.zip.InflaterInputStream(raw);
        } catch (Throwable t) {
            Log.w(TAG, "web_decompress_fail " + t.getClass().getSimpleName());
        }
        return raw;
    }

    /** search/weather 用的窄口：只认 WebFetchGuard.ALLOWED_HOSTS，UTF-8。 */
    static String httpGet(String rawUrl) throws Exception {
        HttpResult r = httpRequest(rawUrl, "text/html,application/json;q=0.9,*/*;q=0.8", true);
        if (r == null || r.code != 200 || r.body == null) return null;
        return new String(r.body, "UTF-8");
    }

    /** 天气这类慢接口：连接 10s、读取 12s。 */
    static String httpGetSlow(String rawUrl) throws Exception {
        HttpResult r = httpRequest(rawUrl, "application/json", true, 10_000, 12_000);
        if (r == null || r.code != 200 || r.body == null) return null;
        return new String(r.body, "UTF-8");
    }
}
