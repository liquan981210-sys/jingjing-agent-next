package fun.sdansku.jingjing;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

/**
 * OpenAI 兼容 /embeddings 的最小客户端。
 *
 * 向量只是记忆召回的增强项：任何失败都返回 null，绝不把异常抛给调用方，
 * 让回复链路在没配 embedding 或服务端抽风时自动退回关键词召回。
 */
public final class EmbeddingClient {
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    /** 一条记忆最多送这么多字，超长输入容易被服务端拒。 */
    static final int MAX_INPUT_CHARS = 1_200;

    private EmbeddingClient() {}

    /**
     * 从 chat 端点推出 embeddings 端点：剥掉 /chat/completions、查询串与尾斜杠，
     * 再拼 /embeddings。传空串返回空串（调用方据此判断「没配」）。
     */
    static String endpointOf(String chatUrl) {
        String u = chatUrl == null ? "" : chatUrl.trim();
        if (u.isEmpty()) return "";
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        String lower = u.toLowerCase();
        int cut = lower.lastIndexOf("/chat/completions");
        if (cut > 0) u = u.substring(0, cut);
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u.isEmpty() ? "" : u + "/embeddings";
    }

    /** 单条文本 → 向量；失败（网络、鉴权、格式、维度异常）返回 null。 */
    static float[] embed(String chatUrl, String key, String model, String text) {
        String endpoint = endpointOf(chatUrl);
        String m = model == null ? "" : model.trim();
        String input = text == null ? "" : text.trim();
        if (endpoint.isEmpty() || m.isEmpty() || input.isEmpty()) return null;
        if (input.length() > MAX_INPUT_CHARS) input = input.substring(0, MAX_INPUT_CHARS);
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            if (!"https".equalsIgnoreCase(url.getProtocol())) return null;
            JSONObject body = new JSONObject().put("model", m).put("input", input);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_REQUEST_BYTES) return null;

            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            if (key != null && !key.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + key.trim());
            }
            OutputStream out = conn.getOutputStream();
            try {
                out.write(payload);
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String raw = readAll(conn.getInputStream(), MAX_RESPONSE_BYTES);
            if (raw == null || raw.isEmpty()) return null;
            JSONObject json = new JSONObject(raw);
            JSONArray data = json.optJSONArray("data");
            if (data == null || data.length() == 0) return null;
            JSONObject first = data.optJSONObject(0);
            if (first == null) return null;
            JSONArray vec = first.optJSONArray("embedding");
            if (vec == null || vec.length() == 0 || vec.length() > 8192) return null;
            float[] result = new float[vec.length()];
            for (int i = 0; i < vec.length(); i++) {
                double v = vec.optDouble(i, Double.NaN);
                if (Double.isNaN(v)) return null;
                result[i] = (float) v;
            }
            return result;
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in, int maxBytes) {
        if (in == null) return null;
        ByteArrayOutputStream buf = new ByteArrayOutputStream(4096);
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

    /** float[] ↔ BLOB：固定小端 float32，读取时按长度还原。 */
    static byte[] toBytes(float[] vec) {
        if (vec == null || vec.length == 0) return null;
        byte[] out = new byte[vec.length * 4];
        for (int i = 0; i < vec.length; i++) {
            int bits = Float.floatToIntBits(vec[i]);
            out[i * 4] = (byte) (bits & 0xFF);
            out[i * 4 + 1] = (byte) ((bits >>> 8) & 0xFF);
            out[i * 4 + 2] = (byte) ((bits >>> 16) & 0xFF);
            out[i * 4 + 3] = (byte) ((bits >>> 24) & 0xFF);
        }
        return out;
    }

    static float[] fromBytes(byte[] raw) {
        if (raw == null || raw.length < 4 || raw.length % 4 != 0) return null;
        int n = raw.length / 4;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            int bits = (raw[i * 4] & 0xFF)
                    | ((raw[i * 4 + 1] & 0xFF) << 8)
                    | ((raw[i * 4 + 2] & 0xFF) << 16)
                    | ((raw[i * 4 + 3] & 0xFF) << 24);
            out[i] = Float.intBitsToFloat(bits);
        }
        return out;
    }

    /** 余弦相似度；任一维不一致或零向量返回 -1。 */
    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return -1;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na <= 0 || nb <= 0) return -1;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
