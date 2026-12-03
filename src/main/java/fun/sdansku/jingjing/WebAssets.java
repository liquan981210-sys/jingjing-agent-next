package fun.sdansku.jingjing;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * WebView 的本地资源投递：把内置页面、表情缩略图从私有目录读出来交给内核。
 *
 * 从 {@link MainActivity} 拆出来是因为这几件事只回答「这个 URL 该给什么字节」，
 * 与页面生命周期、桥接调用无关；拆开后活动的 onCreate 能短一大截。
 * 校验仍保留在这里：只认内置资产目录与表情缩略图，其余一律拒绝。
 */
final class WebAssets {
    /** 宿主活动，用于取私有目录与配置。 */
    private final MainActivity activity;

    /** 绑定宿主活动。 */
    WebAssets(MainActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    static boolean sameOrigin(Uri uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme())
                && "appassets.androidplatform.net".equalsIgnoreCase(uri.getHost())
                && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    WebResourceResponse asset(Uri uri, String method) {
        if (!sameOrigin(uri) || !"GET".equals(method)) return denied(403, "Forbidden");
        String path = uri.getPath();
        if (path != null && path.startsWith("/emoji/thumb/")) return emojiThumb(path);
        if (path == null || !path.startsWith("/ui/") || path.indexOf('\\') >= 0
                || path.indexOf('\0') >= 0) return denied(403, "Forbidden");
        for (String segment : path.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) return denied(403, "Forbidden");
        }
        Map<String, String> headers = new HashMap<>();
        boolean immutableAsset = path.matches("^/ui/assets/index-[A-Za-z0-9_-]{8,}\\.(js|css)$");
        headers.put("Cache-Control", immutableAsset
                ? "public, max-age=31536000, immutable" : "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Security-Policy", "default-src 'self'; connect-src 'none'; "
                + "script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                + "font-src 'self'; object-src 'none'; frame-src 'none'; worker-src 'none'; "
                + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        try {
            return new WebResourceResponse(mime(path), "UTF-8", 200, "OK", headers,
                    activity.getAssets().open(path.substring(1)));
        } catch (IOException | RuntimeException ignored) {
            return denied(404, "Not Found");
        }
    }

    /**
     * 表情缩略图：/emoji/thumb/<32位md5>.png
     * 只允许当前账号目录下的规范文件名，拒绝任何路径片段；文件不在就 404。
     */
    WebResourceResponse emojiThumb(String path) {
        String name = path.substring("/emoji/thumb/".length());
        if (!name.endsWith(".png")) return denied(404, "Not Found");
        String md5 = name.substring(0, name.length() - 4);
        if (!EmojiLibrary.validMd5(md5)) return denied(403, "Forbidden");
        String account = EmojiLibrary.normalizeAccount(
                activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).getString("wechat_account", ""));
        String dir = EmojiFileStore.safeDir(account);
        File base = new File(new File(activity.getFilesDir(), "emoji_thumbs"), dir);
        File f = new File(base, md5.toLowerCase(java.util.Locale.ROOT) + ".png");
        try {
            String canonicalBase = base.getCanonicalPath();
            if (!f.getCanonicalPath().startsWith(canonicalBase + File.separator)) {
                return denied(403, "Forbidden");
            }
        } catch (IOException e) {
            return denied(404, "Not Found");
        }
        if (!f.isFile()) return denied(404, "Not Found");
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "public, max-age=604800");
        headers.put("X-Content-Type-Options", "nosniff");
        try {
            return new WebResourceResponse("image/png", null, 200, "OK", headers,
                    new java.io.FileInputStream(f));
        } catch (IOException e) {
            return denied(404, "Not Found");
        }
    }

    static WebResourceResponse denied(int code, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", code, reason,
                new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
    }

    static String mime(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json") || p.endsWith(".map")) return "application/json";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".ttf")) return "font/ttf";
        return "application/octet-stream";
    }

}
