package fun.sdansku.jingjing;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 生图接口：调用 OpenAI 兼容的 /images/generations 并压缩成 JPEG。
 *
 * 从 {@link ModelClient} 拆出来是因为它的输入输出都是图片，
 * 与文本对话链路没有交集；失败语义也与聊天不同（没有重试与主备）。
 */
final class ModelImage {
    /** 工具类不创建实例。 */
    private ModelImage() {}

    /** Calls an OpenAI-compatible /images/generations endpoint and returns compressed JPEG base64. */
    public static String generateImage(String fullUrl, String key, String model, String prompt) throws Exception {
        URL endpoint = ModelHttp.parseEndpoint(fullUrl);
        ModelHttp.validateKey(key);
        ModelHttp.requireText(model, 256, "Invalid image model.");
        ModelHttp.requireText(prompt, 4000, "Invalid image prompt.");
        byte[] body = new JSONObject()
                .put("model", model)
                .put("prompt", prompt)
                .put("n", 1)
                .put("response_format", "b64_json")
                .toString().getBytes(StandardCharsets.UTF_8);
        String resp = ModelHttp.post(endpoint, key, body);
        JSONArray data = new JSONObject(resp).optJSONArray("data");
        if (data == null || data.length() == 0) throw new IOException("No image returned.");
        JSONObject first = data.getJSONObject(0);
        String b64 = first.optString("b64_json", "");
        byte[] rawBytes;
        if (!b64.isEmpty()) {
            rawBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        } else {
            String imgUrl = first.optString("url", "");
            if (imgUrl.isEmpty()) throw new IOException("Empty image data.");
            rawBytes = ModelHttp.downloadBytes(ModelHttp.parseEndpoint(imgUrl));
        }
        byte[] jpeg = MediaLibrary.compressJpeg(rawBytes);
        if (jpeg == null || jpeg.length == 0) throw new IOException("Image encode failed.");
        return android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP);
    }

}
