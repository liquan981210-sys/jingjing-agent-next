package fun.sdansku.jingjing;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

/**
 * 模型接口的 HTTP 传输层：建连、超时、大小上限、错误归一、流式解析。
 *
 * 从 {@link ModelClient} 拆出来是因为这一层只回答「怎么把一次请求安全地发出去并读回来」，
 * 不关心对话内容、工具调用或提示词。把连接细节集中后，业务侧只面对「发送」和「接收」两件事。
 */
final class ModelHttp {
    /** 日志标签，与模型客户端保持一致。 */
    private static final String TAG = BridgeServer.TAG;
    /** 建连超时。 */
    static final int CONNECT_TIMEOUT_MS = 15_000;
    /** 读超时。 */
    static final int READ_TIMEOUT_MS = 30_000;
    /** 普通请求体上限。 */
    static final int MAX_REQUEST_BYTES = 512 * 1024;
    /** 带图片请求体的上限。 */
    static final int MAX_VISION_REQUEST_BYTES = 6 * 1024 * 1024;
    /** 响应体上限。 */
    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    /** 探针请求超时。 */
    static final int PROBE_TIMEOUT_MS = 8_000;
    /** 探针响应上限。 */
    static final int PROBE_MAX_BYTES = 64 * 1024;

    /** Discards at most PROBE_MAX_BYTES so a large reply cannot stall the probe. */
    static void drain(InputStream input) throws IOException {
        byte[] buffer = new byte[8_192];
        int total = 0;
        int count;
        while (total < PROBE_MAX_BYTES
                && (count = input.read(buffer, 0,
                        Math.min(buffer.length, PROBE_MAX_BYTES - total))) != -1) {
            total += count;
        }
    }

    static byte[] downloadBytes(URL url) throws IOException {
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        try {
            if (conn.getResponseCode() >= 300) throw new IOException("Image fetch failed");
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > 8 * 1024 * 1024) throw new IOException("Image too large");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    static byte[] readBytesLimited(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > max) throw new IOException("Response too large");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    static URL parseEndpoint(String fullUrl) {
        requireText(fullUrl, 4_096, "Invalid HTTPS model endpoint.");
        try {
            URI uri = new URI(fullUrl);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535) {
                return uri.toURL();
            }
        } catch (URISyntaxException | MalformedURLException e) {
            // The URL may contain credentials or other sensitive data.
        }
        throw new IllegalArgumentException("Invalid HTTPS model endpoint.");
    }

    static void validateKey(String key) {
        requireText(key, 4_096, "Invalid API key.");
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c <= ' ' || c > '~') {
                throw new IllegalArgumentException("Invalid API key.");
            }
        }
    }

    static void requireText(String value, int maxChars, String error) {
        if (value == null || value.length() > maxChars || value.trim().isEmpty()) {
            throw new IllegalArgumentException(error);
        }
    }

    static String post(URL endpoint, String key, byte[] request) throws IOException {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) endpoint.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Accept", "application/json");
            connection.setFixedLengthStreamingMode(request.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(request);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new SafeResponseException("Model request failed (HTTP " + status + ").");
            }
            if (connection.getContentLength() > MAX_RESPONSE_BYTES) {
                throw new SafeResponseException("Model response is too large.");
            }
            try (InputStream input = connection.getInputStream()) {
                return readResponse(input);
            }
        } catch (SafeResponseException e) {
            // Drop suppressed exceptions from closing the response stream.
            throw new IOException(e.getMessage());
        } catch (IOException | RuntimeException e) {
            throw new IOException("Could not reach model endpoint.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /** 增量文本回调：模型每吐一段就调一次。实现方只做收集/展示，不要耗时太久。 */
    public interface StreamSink {
        void onDelta(String delta);
    }

    /** 网关明确不支持 stream（400/415/422）时抛这个，调用方据此退回非流式。 */
    static final class StreamUnsupported extends IOException {
        StreamUnsupported() { super("stream_unsupported"); }
    }

    /** 一旦某个网关拒绝了 SSE，就别每轮都撞一次墙。 */
    static volatile boolean streamDisabled = false;

    /**
     * 流式请求：边收边把增量文本交给 sink，最后把整段拼成一个**与普通响应同构**的 JSON，
     * 这样上面的工具循环一行都不用改。网关若忽略 stream 直接回普通 JSON，这里也照吃，
     * 此时 sink 不会被调用，调用方看到「没收到任何增量」就会自己走原来的整段发送路径。
     */
    static JSONObject streamCompletion(URL endpoint, String key, byte[] request,
                                               StreamSink sink) throws IOException, JSONException {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) endpoint.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Accept", "text/event-stream");
            connection.setFixedLengthStreamingMode(request.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(request);
            }
            int status = connection.getResponseCode();
            if (status == 400 || status == 415 || status == 422) {
                throw new StreamUnsupported();
            }
            if (status < 200 || status >= 300) {
                throw new SafeResponseException("Model request failed (HTTP " + status + ").");
            }
            String ctype = connection.getContentType();
            boolean sse = ctype != null
                    && ctype.toLowerCase(java.util.Locale.US).contains("event-stream");
            if (!sse) {
                // 网关无视了 stream：当作普通响应读完，sink 不触发，上层自然退回整段发送。
                return new JSONObject(readResponse(connection.getInputStream()));
            }

            StringBuilder content = new StringBuilder();
            JSONArray acc = new JSONArray();
            String finishReason = null;
            JSONObject usage = null;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(connection.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || !line.startsWith("data:")) continue;
                    String payload = line.substring(5).trim();
                    if ("[DONE]".equals(payload)) break;
                    JSONObject ev;
                    try {
                        ev = new JSONObject(payload);
                    } catch (JSONException malformed) {
                        continue; // 心跳/注释行，跳过
                    }
                    if (usage == null && ev.optJSONObject("usage") != null) {
                        usage = ev.optJSONObject("usage");
                    }
                    JSONArray choices = ev.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) continue;
                    Object chObj = choices.opt(0);
                    if (!(chObj instanceof JSONObject)) continue;
                    JSONObject choice = (JSONObject) chObj;
                    String fr = choice.optString("finish_reason", "");
                    if (!fr.isEmpty() && !"null".equals(fr)) finishReason = fr;
                    JSONObject delta = choice.optJSONObject("delta");
                    if (delta == null) delta = choice.optJSONObject("message");
                    if (delta == null) continue;
                    Object piece = delta.opt("content");
                    if (piece instanceof String && !((String) piece).isEmpty()) {
                        String text = (String) piece;
                        content.append(text);
                        try {
                            sink.onDelta(text);
                        } catch (RuntimeException ignored) {
                            // 展示层出问题绝不能拖垮整轮生成
                        }
                    }
                    JSONArray calls = delta.optJSONArray("tool_calls");
                    if (calls != null) mergeToolCallDeltas(acc, calls);
                }
            }
            JSONObject msg = new JSONObject().put("role", "assistant");
            msg.put("content", content.length() == 0 ? JSONObject.NULL : content.toString());
            if (acc.length() > 0) msg.put("tool_calls", acc);
            JSONObject choice = new JSONObject().put("message", msg)
                    .put("finish_reason", finishReason == null ? "stop" : finishReason);
            JSONObject out = new JSONObject().put("choices", new JSONArray().put(choice));
            if (usage != null) out.put("usage", usage);
            return out;
        } catch (StreamUnsupported e) {
            throw e;
        } catch (SafeResponseException e) {
            throw new IOException(e.getMessage());
        } catch (IOException | RuntimeException e) {
            throw new IOException("Could not reach model endpoint.");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** SSE 的 tool_calls 是按 index 分片下发的：id/name 通常只在第一片，arguments 要拼接。 */
    static void mergeToolCallDeltas(JSONArray acc, JSONArray deltas) throws JSONException {
        for (int i = 0; i < deltas.length(); i++) {
            Object item = deltas.opt(i);
            if (!(item instanceof JSONObject)) continue;
            JSONObject d = (JSONObject) item;
            int idx = d.optInt("index", -1);
            if (idx < 0 || idx > 63) idx = Math.min(acc.length(), 63);
            while (acc.length() <= idx) {
                acc.put(new JSONObject().put("id", "").put("type", "function")
                        .put("function", new JSONObject().put("name", "").put("arguments", "")));
            }
            Object slotObj = acc.opt(idx);
            if (!(slotObj instanceof JSONObject)) continue;
            JSONObject slot = (JSONObject) slotObj;
            String id = d.optString("id", "");
            if (!id.isEmpty()) slot.put("id", id);
            String type = d.optString("type", "");
            if (!type.isEmpty()) slot.put("type", type);
            Object fnObj = d.opt("function");
            if (!(fnObj instanceof JSONObject)) continue;
            Object slotFnObj = slot.opt("function");
            if (!(slotFnObj instanceof JSONObject)) continue;
            JSONObject slotFn = (JSONObject) slotFnObj;
            JSONObject fn = (JSONObject) fnObj;
            String name = fn.optString("name", "");
            if (!name.isEmpty() && slotFn.optString("name", "").isEmpty()) slotFn.put("name", name);
            String args = fn.optString("arguments", "");
            if (!args.isEmpty()) slotFn.put("arguments", slotFn.optString("arguments", "") + args);
        }
    }

    static String get(URL endpoint, String key) throws IOException {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) endpoint.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(CONNECT_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setRequestProperty("Accept", "application/json");
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new SafeResponseException("Model list request failed (HTTP " + status + ").");
            }
            if (connection.getContentLength() > MAX_RESPONSE_BYTES) {
                throw new SafeResponseException("Model list response is too large.");
            }
            try (InputStream input = connection.getInputStream()) {
                return readResponse(input);
            }
        } catch (SafeResponseException e) {
            // Drop suppressed exceptions from closing the response stream.
            throw new IOException(e.getMessage());
        } catch (IOException | RuntimeException e) {
            throw new IOException("Could not reach model endpoint.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static String readResponse(InputStream input) throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        byte[] buffer = new byte[8_192];
        int count;
        while ((count = input.read(buffer, 0,
                Math.min(buffer.length, MAX_RESPONSE_BYTES - response.size() + 1))) != -1) {
            if (count > MAX_RESPONSE_BYTES - response.size()) {
                throw new SafeResponseException("Model response is too large.");
            }
            response.write(buffer, 0, count);
        }
        return new String(response.toByteArray(), StandardCharsets.UTF_8);
    }

    static final class SafeResponseException extends IOException {
        static final long serialVersionUID = 1L;

        SafeResponseException(String message) {
            super(message);
        }
    }
}
