package fun.sdansku.jingjing;

import android.content.Context;
import android.content.pm.PackageInfo;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 版本检查：只读 GitHub Releases latest 的 tag_name，不下载、不安装、不弹安装器。
 * 纯 JDK 网络栈 + org.json（Android 自带），无第三方依赖。
 */
final class UpdateCheck {
    static final String REPO = "liquan981210-sys/jingjing";
    static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String UA = "jingjing-updater";
    private static final int TIMEOUT_MS = 8000;

    private UpdateCheck() {}

    /**
     * 读取最新 release 的 tag_name（去掉前导 v/V）。失败（网络、限流、解析）一律返回 null。
     */
    static String latestTag() {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(API).openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            in = conn.getInputStream();
            StringBuilder body = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) body.append(line);
            JSONObject obj = new JSONObject(body.toString());
            String tag = obj.optString("tag_name", "").trim();
            while (!tag.isEmpty() && (tag.charAt(0) == 'v' || tag.charAt(0) == 'V')) {
                tag = tag.substring(1).trim();
            }
            return tag.isEmpty() ? null : tag;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 按 . / - 分段比较版本串。数字段按整数比，混入非数字段则整段按字符串比；
     * 一方先结束则短的小。返回负数 a&lt;b，0 相等，正数 a&gt;b。
     */
    static int compareVersion(String a, String b) {
        String[] left = segments(a);
        String[] right = segments(b);
        int shared = Math.min(left.length, right.length);
        for (int i = 0; i < shared; i++) {
            int cmp = compareSegment(left[i], right[i]);
            if (cmp != 0) return cmp;
        }
        if (left.length == right.length) return 0;
        return left.length < right.length ? -1 : 1;
    }

    /** 运行时读 versionName（构建脚本会改它，代码里不写死版本号）。 */
    static String currentVersion(Context context) {
        if (context == null) return "";
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            if (info == null || info.versionName == null) return "";
            return info.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private static String[] segments(String value) {
        String s = value == null ? "" : value.trim();
        if (s.isEmpty()) return new String[0];
        return s.split("[.-]");
    }

    private static int compareSegment(String x, String y) {
        if (isDigits(x) && isDigits(y)) {
            String a = stripLeadingZeros(x);
            String b = stripLeadingZeros(y);
            if (a.length() != b.length()) return a.length() < b.length() ? -1 : 1;
            return Integer.signum(a.compareTo(b));
        }
        return Integer.signum(x.compareTo(y));
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }
}