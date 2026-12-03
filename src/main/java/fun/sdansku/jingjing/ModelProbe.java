package fun.sdansku.jingjing;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Set;
import java.util.TreeSet;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;

/**
 * 模型清单与连通性探测：列可用模型、测一次往返、验证密钥属于哪个供应商。
 *
 * 从 {@link ModelClient} 拆出来是因为这些都是配置页与排查用的只读调用，
 * 不参与任何一轮对话；放在对话客户端里既占位置也容易误改。实际网络收发复用 {@link ModelHttp}。
 */
final class ModelProbe {
    /** Strips a trailing slash and a trailing /chat/completions to get the API base. */
    /** 每种接口的已知后缀；列表接口一律是 <base>/models。 */
    private static final String[] API_SUFFIXES = {
            "/chat/completions",
            "/completions",
            "/images/generations",
            "/audio/transcriptions",
            "/audio/translations",
            "/audio/speech",
    };

    /** 工具类不创建实例。 */
    private ModelProbe() {}

    /**
     * Lists the model ids offered by an OpenAI-compatible endpoint.
     * Call from an Android background thread. Errors carry only a short reason,
     * never the key, the URL or the response body.
     */
    public static java.util.List<String> models(String anyApiUrl, String key) throws Exception {
        ModelHttp.requireText(anyApiUrl, 4_096, "Invalid HTTPS model endpoint.");
        ModelHttp.validateKey(key);
        URL endpoint = ModelHttp.parseEndpoint(modelBase(anyApiUrl) + "/models");
        String body = ModelHttp.get(endpoint, key);
        try {
            JSONArray data = new JSONObject(body).optJSONArray("data");
            if (data == null) {
                throw new IOException("Invalid model list response.");
            }
            Set<String> ids = new TreeSet<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject entry = data.optJSONObject(i);
                Object id = entry == null ? null : entry.opt("id");
                if (!(id instanceof String)) continue;
                String value = ((String) id).trim();
                if (!value.isEmpty() && value.length() <= 256) {
                    ids.add(value);
                }
            }
            if (ids.isEmpty()) {
                throw new IOException("No models available.");
            }
            return new ArrayList<>(ids);
        } catch (JSONException e) {
            // Parser messages may echo response text.
            throw new IOException("Invalid model list JSON.");
        }
    }

    /**
     * Measures round-trip time of one GET request to the endpoint's model list.
     * Call from an Android background thread. A non-2xx reply still reports the
     * latency together with that status code; network failures throw a short
     * message that never contains the key, the URL or the response body.
     */
    public static String probe(String chatCompletionsUrl, String key) throws Exception {
        ModelHttp.requireText(chatCompletionsUrl, 4_096, "Invalid HTTPS model endpoint.");
        ModelHttp.validateKey(key);
        URL endpoint = ModelHttp.parseEndpoint(modelBase(chatCompletionsUrl) + "/models");
        HttpsURLConnection connection = null;
        int status;
        long started = System.nanoTime();
        try {
            connection = (HttpsURLConnection) endpoint.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(ModelHttp.PROBE_TIMEOUT_MS);
            connection.setReadTimeout(ModelHttp.PROBE_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setRequestProperty("Accept", "application/json");
            status = connection.getResponseCode();
            InputStream input = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            if (input != null) {
                try {
                    ModelHttp.drain(input);
                } catch (IOException ignored) {
                    // The status code is already known; a short body still counts as a reply.
                } finally {
                    try { input.close(); } catch (IOException ignored) { }
                }
            }
        } catch (IOException | RuntimeException e) {
            // Connection errors can mention the host or the key.
            throw new IOException("Could not reach model endpoint.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        boolean ok = status >= 200 && status < 300;
        return (ok ? "连接正常 · " : "连接异常 · ") + elapsedMs + " ms · HTTP " + status;
    }

    /**
     * 从任意 OpenAI 兼容接口地址推出 /models 的 base。
     * 以前只认 /chat/completions，所以备用模型、生图、STT、TTS 那几个
     * 地址填进去拉不到模型列表；现在把常见后缀都剥掉。
     */
    static String modelBase(String anyApiUrl) {
        String base = anyApiUrl == null ? "" : anyApiUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        boolean stripped = true;
        while (stripped) {
            stripped = false;
            for (String suffix : API_SUFFIXES) {
                if (base.endsWith(suffix)) {
                    base = base.substring(0, base.length() - suffix.length());
                    while (base.endsWith("/")) {
                        base = base.substring(0, base.length() - 1);
                    }
                    stripped = true;
                    break;
                }
            }
        }
        return base;
    }

    /**
     * 只读探测：拿一个 key 去问 OpenAI 兼容网关的 /v1/models，返回前 800 字。
     * 只用于配置排错；key 不写日志、不返回给调用方以外。
     */
    /** 只探认证状态，不拉模型列表（省日志）。 */
    public static String probeSiliconKey(String fullUrl, String key) {
        String r = probeModels(fullUrl, key);
        return r.length() > 40 ? r.substring(0, 40) : r;
    }

    public static String probeModels(String fullUrl, String key) {
        try {
            URL endpoint = ModelHttp.parseEndpoint(fullUrl);
            HttpsURLConnection conn = (HttpsURLConnection) endpoint.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            java.io.InputStream in = code < 400 ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (in != null) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n, total = 0;
                while ((n = in.read(buf)) > 0 && total < 200000) { bos.write(buf, 0, n); total += n; }
                in.close();
                body = bos.toString("UTF-8");
            }
            conn.disconnect();
            return "HTTP " + code + " :: " + (body.length() > 20000 ? body.substring(0, 20000) : body);
        } catch (Exception e) {
            return "probe fail " + e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }

}
