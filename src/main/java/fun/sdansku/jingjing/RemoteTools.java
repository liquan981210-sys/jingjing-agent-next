package fun.sdansku.jingjing;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.net.HttpURLConnection;

/**
 * 远程工具箱：把「手机干不了」的重活（联网搜索、取网页正文…）外包给服务器。
 *
 * 边界很明确 —— 只发**工具参数**，不发聊天记录、不发人格、不发历史。
 * 服务器侧是 AstrBot 的一个独立 HTTP 插件（不接入它的事件管线），
 * 所以 QQ 机器人那边完全不受影响。
 *
 * 失败策略：任何异常都收敛成「没查到」的一句话，绝不编造结果，
 * 也绝不因为工具箱挂了就把整轮回复搞崩。
 */
final class RemoteTools {
    private static final String TAG = "JingjingBridge";

    static final String PREF_ON = "wechat_remote_tools_on";
    static final String PREF_URL = "wechat_remote_tools_url";
    static final String PREF_TOKEN = "wechat_remote_tools_token";
    /**
     * 事件推送总开关，默认 false。
     * 关着的时候 reply.before / reply.after / message.recall / image.in 一律不发，
     * 行为与加入事件推送之前完全一致。
     */
    static final String PREF_EVENTS_ON = "wechat_events_on";

    static final String EV_REPLY_BEFORE = "reply.before";
    static final String EV_REPLY_AFTER = "reply.after";
    static final String EV_MESSAGE_RECALL = "message.recall";
    static final String EV_IMAGE_IN = "image.in";

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    /** 清单缓存 10 分钟；过期后下一轮回复前刷新一次，不阻塞当前轮。 */
    private static final long REFRESH_INTERVAL_MS = 10 * 60_000L;
    /** 连接失败后短间隔重试，避免每条消息都等待完整的连接超时。 */
    private static final long REFRESH_RETRY_INTERVAL_MS = 30_000L;
    private static final int MAX_TOOLS = 24;

    /** 远程工具名 → 参数名顺序，用于把 packed 字符串还原成 JSON。 */
    private static final Map<String, String[]> PARAMS = new LinkedHashMap<>();
    /** 远程工具的中文显示名（服务端 tools 里的 label 字段）。 */
    private static final Map<String, String> LABELS = new LinkedHashMap<>();
    private static volatile long lastAttemptAt;
    private static volatile int lastConfigHash;
    private static volatile String lastError = "";
    private static boolean refreshInFlight;
    /** /tools 里 plugins 数组的深拷贝缓存；没有时是空数组，绝不返回 null。 */
    private static volatile JSONArray MANIFESTS = new JSONArray();

    private RemoteTools() {}

    static boolean configured(SharedPreferences p) {
        if (p == null) return false;
        return p.getBoolean(PREF_ON, false)
                && !trim(p.getString(PREF_URL, "")).isEmpty()
                && !trim(p.getString(PREF_TOKEN, "")).isEmpty();
    }

    /** 远程工具的中文名；没提供就返回空串，让调用方回退。 */
    static String labelOf(String name) {
        String v = LABELS.get(name);
        return v == null ? "" : v;
    }

    static boolean isRemote(String name) {
        return name != null && PARAMS.containsKey(name);
    }

    static String statusText() {
        if (!lastError.isEmpty()) {
            String state = PARAMS.isEmpty() ? "未连接" : "连接异常";
            String cached = PARAMS.isEmpty() ? "" : " · 缓存 " + PARAMS.size() + " 个工具";
            return state + " · " + lastError + cached;
        }
        if (PARAMS.isEmpty()) {
            return "未连接";
        }
        return "已连接 · " + PARAMS.size() + " 个工具";
    }

    /** 到点则后台刷新；连接失败不阻塞当前回复，并按短间隔重试。 */
    static void refreshIfStale(Context context, SharedPreferences p) {
        if (!configured(p) || context == null) return;
        final int config = configHash(p);
        synchronized (RemoteTools.class) {
            long now = System.currentTimeMillis();
            long interval = lastError.isEmpty() ? REFRESH_INTERVAL_MS : REFRESH_RETRY_INTERVAL_MS;
            if (refreshInFlight || (lastAttemptAt > 0 && config == lastConfigHash
                    && now - lastAttemptAt < interval)) return;
            refreshInFlight = true;
        }
        Context appContext = null;
        try {
            appContext = context.getApplicationContext();
        } catch (Throwable ignored) {
        }
        final Context refreshContext = appContext == null ? context : appContext;
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    refresh(refreshContext, p);
                } catch (Throwable t) {
                    lastError = t.getClass().getSimpleName();
                    lastAttemptAt = System.currentTimeMillis();
                    lastConfigHash = config;
                } finally {
                    synchronized (RemoteTools.class) {
                        refreshInFlight = false;
                    }
                }
            }
        }, "remote-tools-refresh");
        try {
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            synchronized (RemoteTools.class) {
                refreshInFlight = false;
                lastError = "刷新线程启动失败";
                lastAttemptAt = System.currentTimeMillis();
                lastConfigHash = config;
            }
        }
    }

    static synchronized void refresh(Context context, SharedPreferences p) {
        if (!configured(p)) return;
        String base = baseUrl(p);
        lastConfigHash = configHash(p);
        String body = request("GET", base + "/tools", p, null);
        lastAttemptAt = System.currentTimeMillis();
        if (body == null) {
            Log.i(TAG, "remote_tools_refresh fail " + lastError);
            return;
        }
        try {
            JSONObject json = new JSONObject(body);
            JSONArray pluginsEarly = json.optJSONArray("plugins"); // 提前取出，供权限过滤用
            JSONArray tools = json.optJSONArray("tools");
            if (tools == null) {
                lastError = "返回格式不对";
                return;
            }
            List<ToolSpec> specs = new ArrayList<>();
            Map<String, String[]> params = new LinkedHashMap<>();
            Map<String, String> labels = new LinkedHashMap<>();
            for (int i = 0; i < tools.length() && specs.size() < MAX_TOOLS; i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                String name = trim(t.optString("name", ""));
                if (name.isEmpty() || name.length() > 48) continue;
                if (PluginGrants.blockedTool(p, pluginsEarly, name)) continue; // 未授权插件的工具不暴露给模型
                String desc = trim(t.optString("desc", ""));
                String label = trim(t.optString("label", ""));
                JSONArray arr = t.optJSONArray("params");
                List<ToolSpec.Param> list = new ArrayList<>();
                List<String> names = new ArrayList<>();
                if (arr != null) {
                    for (int j = 0; j < arr.length() && j < 6; j++) {
                        JSONObject prm = arr.optJSONObject(j);
                        if (prm == null) continue;
                        String pn = trim(prm.optString("name", ""));
                        if (pn.isEmpty() || pn.length() > 32) continue;
                        String pd = trim(prm.optString("desc", ""));
                        boolean req = prm.optBoolean("required", false);
                        list.add(req ? ToolSpec.Param.req(pn, pd, 500) : ToolSpec.Param.opt(pn, pd, 500));
                        names.add(pn);
                    }
                }
                if (list.isEmpty()) {
                    // 没有参数的工具对模型没意义，跳过
                    continue;
                }
                specs.add(new ToolSpec(name, desc, true,
                        list.toArray(new ToolSpec.Param[0])));
                params.put(name, names.toArray(new String[0]));
                if (!label.isEmpty()) labels.put(name, label);
            }
            PARAMS.clear();
            PARAMS.putAll(params);
            LABELS.clear();
            LABELS.putAll(labels);
            ToolRegistry.setRemote(specs);
            // 顺手把插件清单一起换掉；这一段失败不能影响工具本身，所以单独 try 并只在里面改 MANIFESTS
            try {
                JSONArray plugins = json.optJSONArray("plugins");
                MANIFESTS = plugins == null ? new JSONArray() : new JSONArray(plugins.toString());
            } catch (Exception e) {
                MANIFESTS = new JSONArray();
            }
            lastError = "";
            Log.i(TAG, "remote_tools_refresh ok n=" + specs.size());
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName();
            Log.i(TAG, "remote_tools_refresh parse_fail " + lastError);
        }
    }

    /** 执行一个远程工具；packed 是 ToolSpec.normalize 的产物。 */
    static String call(SharedPreferences p, String name, String packed) {
        if (!configured(p)) return "远程工具箱没开。";
        String[] names = PARAMS.get(name);
        if (names == null) return "没有这个远程工具。";
        JSONObject args = new JSONObject();
        try {
            if (names.length == 1) {
                args.put(names[0], packed == null ? "" : packed);
            } else {
                Map<String, String> map = ToolSpec.unpack(packed);
                if (map == null) return "参数格式不对。";
                for (Map.Entry<String, String> e : map.entrySet()) {
                    args.put(e.getKey(), e.getValue());
                }
            }
        } catch (Exception e) {
            return "参数格式不对。";
        }
        JSONObject body = new JSONObject();
        try {
            body.put("name", name);
            body.put("args", args);
        } catch (Exception e) {
            return "参数格式不对。";
        }
        String resp = request("POST", baseUrl(p) + "/call", p, body.toString());
        if (resp == null) {
            return "远程工具箱连不上（" + lastError + "）。";
        }
        try {
            JSONObject json = new JSONObject(resp);
            if (!json.optBoolean("ok", false)) {
                String err = trim(json.optString("error", ""));
                Log.i(TAG, "remote_tool_fail " + name + " " + err);
                return "远程工具报错：" + (err.isEmpty() ? "未知原因" : err);
            }
            String text = json.optString("text", "");
            Log.i(TAG, "remote_tool_ok " + name + " len=" + text.length());
            return text;
        } catch (Exception e) {
            return "远程工具箱返回格式不对。";
        }
    }

    // ------------------------------------------------- 插件清单 / 配置 / 事件

    /** 当前缓存的插件清单（/tools 的 plugins 数组深拷贝）；无则返回空 JSONArray（非 null）。 */
    static JSONArray pluginManifests() {
        try {
            return new JSONArray(MANIFESTS.toString());
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** GET /config → 返回整份 config JSONObject（含 plugins 子对象）；失败/未配置返回 null。 */
    static JSONObject fetchConfig(SharedPreferences p) {
        if (!configured(p)) return null;
        String body = requestWithTimeout("GET", baseUrl(p) + "/config", p, null,
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        if (body == null) return null;
        try {
            JSONObject json = new JSONObject(body);
            if (!json.optBoolean("ok", false)) return null;
            return json.optJSONObject("config");
        } catch (Throwable t) {
            return null;
        }
    }

    /** POST /config {"patch": patch}；成功返回 true。 */
    static boolean postConfig(SharedPreferences p, JSONObject patch) {
        if (!configured(p)) return false;
        JSONObject body = new JSONObject();
        try {
            body.put("patch", patch == null ? new JSONObject() : patch);
        } catch (Throwable t) {
            return false;
        }
        String resp = requestWithTimeout("POST", baseUrl(p) + "/config", p, body.toString(),
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        if (resp == null) return false;
        try {
            return new JSONObject(resp).optBoolean("ok", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 异步推送事件：新线程 fire-and-forget，connect/read 各 200ms。
     * 不阻塞调用线程，任何异常都吞掉 —— 事件推送失败绝不能让聊天卡住。
     */
    static void pushEvent(final SharedPreferences p, final String event, JSONObject data) {
        if (p == null || event == null || event.isEmpty()) return;
        if (!p.getBoolean(PREF_EVENTS_ON, false)) return;
        if (!configured(p)) return;
        final JSONObject payload = data == null ? new JSONObject() : data;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject body = new JSONObject();
                    body.put("event", event);
                    body.put("data", payload);
                    requestWithTimeout("POST", baseUrl(p) + "/event", p, body.toString(), 200, 200);
                } catch (Throwable ignored) {
                }
            }
        }, "jingjing-event");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 同步推送 reply.before，用于让服务器做「回话前」改写。
     * 开关关 → null；服务器返回 ok 且 text 非空 → 返回该 text；否则 null（调用方用原文）。
     */
    static String eventReplyBefore(SharedPreferences p, String talker, String text) {
        if (p == null) return null;
        if (!p.getBoolean(PREF_EVENTS_ON, false)) return null;
        if (!configured(p)) return null;
        try {
            JSONObject data = new JSONObject();
            data.put("talker", talker == null ? "" : talker);
            data.put("text", text == null ? "" : text);
            JSONObject body = new JSONObject();
            body.put("event", EV_REPLY_BEFORE);
            body.put("data", data);
            String resp = requestWithTimeout("POST", baseUrl(p) + "/event", p, body.toString(), 200, 200);
            if (resp == null) return null;
            JSONObject json = new JSONObject(resp);
            if (!json.optBoolean("ok", false)) return null;
            String rewritten = trim(json.optString("text", ""));
            return rewritten.isEmpty() ? null : rewritten;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ HTTP

    /** 是否本机回环地址：只有回环允许走明文 http，其余一律必须 https。 */
    private static boolean isLoopback(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase();
        while (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        return "127.0.0.1".equals(h)
                || "localhost".equals(h)
                || "::1".equals(h)
                || "0:0:0:0:0:0:0:1".equals(h);
    }

    private static String baseUrl(SharedPreferences p) {
        String u = trim(p.getString(PREF_URL, ""));
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /** 只用于检测 URL/token 是否变化；不保存或记录明文 token。 */
    private static int configHash(SharedPreferences p) {
        String url = baseUrl(p);
        String token = trim(p.getString(PREF_TOKEN, ""));
        return 31 * url.hashCode() + token.hashCode();
    }

    private static String request(String method, String url, SharedPreferences p, String payload) {
        return requestWithTimeout(method, url, p, payload, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    /** 和 request 同一套逻辑，只是超时可调（事件推送用 200ms 的短超时）。 */
    private static String requestWithTimeout(String method, String url, SharedPreferences p, String payload,
                                             int connectMs, int readMs) {
        HttpURLConnection conn = null;
        URL target = null;
        try {
            target = new URL(url);
            String proto = target.getProtocol();
            boolean loopback = isLoopback(target.getHost());
            // 服务器走 https；本机回环（本地工具箱）允许明文 http
            if (!"https".equalsIgnoreCase(proto)
                    && !(loopback && "http".equalsIgnoreCase(proto))) {
                lastError = loopback ? "回环只支持 http/https" : "只支持 https（本机回环除外）";
                return null;
            }
            conn = (HttpURLConnection) target.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Authorization", "Bearer " + trim(p.getString(PREF_TOKEN, "")));
            conn.setRequestProperty("Accept", "application/json");
            if (payload != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                OutputStream out = conn.getOutputStream();
                try {
                    out.write(bytes);
                } finally {
                    out.close();
                }
            }
            int code = conn.getResponseCode();
            if (code == 403) {
                lastError = "token 不对";
                return null;
            }
            if (code < 200 || code >= 300) {
                lastError = "HTTP " + code;
                return null;
            }
            String text = readAll(conn.getInputStream(), MAX_RESPONSE_BYTES);
            if (text == null) {
                lastError = "响应过大";
                return null;
            }
            return text;
        } catch (Throwable t) {
            lastError = connectionError(t, target);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in, int maxBytes) {
        if (in == null) return null;
        ByteArrayOutputStream buf = new ByteArrayOutputStream(8192);
        byte[] chunk = new byte[8192];
        int total = 0;
        try {
            int n;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                buf.write(chunk, 0, n);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        try {
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String connectionError(Throwable error, URL target) {
        String host = target == null ? "" : trim(target.getHost());
        String port = "";
        if (target != null) {
            int value = target.getPort() >= 0 ? target.getPort() : target.getDefaultPort();
            if (value >= 0) port = ":" + value;
        }
        String address = host.isEmpty() ? "" : " " + host + port;
        if (error instanceof ConnectException) {
            return isLoopback(host)
                    ? "本机服务拒绝连接" + address + "（检查服务是否运行及端口）"
                    : "连接被拒绝" + address + "（检查服务监听端口）";
        }
        if (error instanceof UnknownHostException) return "域名无法解析" + address;
        return error == null ? "连接失败" : error.getClass().getSimpleName();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
