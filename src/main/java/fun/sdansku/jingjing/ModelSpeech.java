package fun.sdansku.jingjing;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.net.URL;

import javax.net.ssl.HttpsURLConnection;

/**
 * 语音接口：转写（STT）与合成（TTS）。
 *
 * 从 {@link ModelClient} 拆出来是因为这两件事只跟音频打交道，
 * 与对话、工具调用无关；拆开后模型客户端只剩「说话」，媒体能力各自独立。
 */
final class ModelSpeech {
    /** 工具类不创建实例。 */
    private ModelSpeech() {}

    static final class SpeechAudio {
        final byte[] pcm;
        final int sampleRate;
        SpeechAudio(byte[] pcm, int sampleRate) { this.pcm = pcm; this.sampleRate = sampleRate; }
    }


    /** Calls an OpenAI-compatible /audio/transcriptions endpoint with a WAV payload. */
    public static String transcribeAudio(String fullUrl, String key, String model, byte[] wavBytes) throws Exception {
        URL endpoint = ModelHttp.parseEndpoint(fullUrl);
        ModelHttp.validateKey(key);
        ModelHttp.requireText(model, 256, "Invalid STT model.");
        if (wavBytes == null || wavBytes.length < 44) throw new IllegalArgumentException("Invalid audio.");
        String boundary = "----JingjingAudio" + System.currentTimeMillis();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(wavBytes.length + 512);
        String head1 = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + model + "\r\n--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n";
        String tail = "\r\n--" + boundary + "--\r\n";
        bos.write(head1.getBytes(StandardCharsets.UTF_8));
        bos.write(wavBytes);
        bos.write(tail.getBytes(StandardCharsets.UTF_8));

        HttpsURLConnection conn = (HttpsURLConnection) endpoint.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(ModelHttp.CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(ModelHttp.READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + key);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setRequestProperty("Accept", "application/json");
        byte[] body = bos.toByteArray();
        conn.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("STT failed (HTTP " + code + ")");
            String json = new String(ModelHttp.readBytesLimited(conn.getInputStream(), ModelHttp.MAX_RESPONSE_BYTES), StandardCharsets.UTF_8);
            return new JSONObject(json).optString("text", "").trim();
        } finally {
            conn.disconnect();
        }
    }

    /** Calls an OpenAI-compatible /audio/speech endpoint returning 16-bit mono PCM (or WAV). */
    public static SpeechAudio synthesizeSpeech(String fullUrl, String key, String model, String voice, String text) throws Exception {
        URL endpoint = ModelHttp.parseEndpoint(fullUrl);
        ModelHttp.validateKey(key);
        ModelHttp.requireText(model, 256, "Invalid TTS model.");
        ModelHttp.requireText(text, 2000, "Invalid TTS text.");
        String v = (voice == null || voice.trim().isEmpty()) ? "alloy" : voice.trim();
        byte[] body = new JSONObject()
                .put("model", model)
                .put("input", text)
                .put("voice", v)
                .put("response_format", "pcm")
                .toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection conn = (HttpsURLConnection) endpoint.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(ModelHttp.CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(ModelHttp.READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + key);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = "";
                java.io.InputStream es = conn.getErrorStream();
                if (es != null) {
                    java.io.ByteArrayOutputStream eb = new java.io.ByteArrayOutputStream();
                    byte[] eb2 = new byte[2048]; int en;
                    while ((en = es.read(eb2)) > 0) eb.write(eb2, 0, en);
                    err = eb.toString("UTF-8");
                }
                throw new IOException("TTS failed (HTTP " + code + ") " + err.substring(0, Math.min(300, err.length())));
            }
            byte[] raw = ModelHttp.readBytesLimited(conn.getInputStream(), 4 * 1024 * 1024);
            int sr = 24000;
            if (raw.length > 44 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F') {
                sr = (raw[24] & 0xFF) | ((raw[25] & 0xFF) << 8) | ((raw[26] & 0xFF) << 16) | ((raw[27] & 0xFF) << 24);
                if (sr < 8000 || sr > 48000) sr = 24000;
                byte[] pcm = new byte[raw.length - 44];
                System.arraycopy(raw, 44, pcm, 0, pcm.length);
                return new SpeechAudio(pcm, sr);
            }
            return new SpeechAudio(raw, sr);
        } finally {
            conn.disconnect();
        }
    }

    /** 硅基等网关：不传 voice 字段，用模型默认音色。 */
    public static SpeechAudio synthesizeSpeechNoVoice(String fullUrl, String key, String model,
                                                       String text, String format) throws Exception {
        URL endpoint = ModelHttp.parseEndpoint(fullUrl);
        ModelHttp.validateKey(key);
        JSONObject o = new JSONObject().put("model", model).put("input", text);
        if (format != null && !format.isEmpty()) o.put("response_format", format);
        byte[] body = o.toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection conn = (HttpsURLConnection) endpoint.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(ModelHttp.CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(ModelHttp.READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + key);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int code = conn.getResponseCode();
            String err = "";
            if (code < 200 || code >= 300) {
                java.io.InputStream es = conn.getErrorStream();
                if (es != null) {
                    java.io.ByteArrayOutputStream eb = new java.io.ByteArrayOutputStream();
                    byte[] b2 = new byte[2048]; int en;
                    while ((en = es.read(b2)) > 0) eb.write(b2, 0, en);
                    err = eb.toString("UTF-8");
                }
                throw new IOException("TTS " + code + " " + err.substring(0, Math.min(200, err.length())));
            }
            byte[] raw = ModelHttp.readBytesLimited(conn.getInputStream(), 4 * 1024 * 1024);
            return new SpeechAudio(raw, 24000);
        } finally { conn.disconnect(); }
    }

}
