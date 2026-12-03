package fun.sdansku.jingjing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * RFC6455 握手：客户端发 HTTP Upgrade 请求，服务端校验后回 101 Switching Protocols。
 *
 * 只服务本机回环桥（127.0.0.1:38999），不处理子协议、扩展与 Origin；
 * 握手完成后同一对字节流交给 {@link WsFrame} 继续按帧收发。
 */
final class WsHandshake {
    /** WebSocket 规范固定 GUID，用于计算 Sec-WebSocket-Accept。 */
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    /** 握手请求头上限，防止恶意超长头部占内存。 */
    private static final int MAX_HEADER_BYTES = 8 * 1024;
    /** 客户端随机 nonce 生成源。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 工具类不创建实例。 */
    private WsHandshake() {}

    /** 服务端：读取并校验 Upgrade 请求，回 101；不合法则抛 IOException。 */
    static void accept(InputStream in /* 原始输入 */, OutputStream out /* 原始输出 */) throws IOException {
        String head = readHeader(in);
        String key = headerValue(head, "sec-websocket-key");
        String upgrade = headerValue(head, "upgrade");
        if (key == null || key.isEmpty() || upgrade == null
                || !upgrade.toLowerCase(java.util.Locale.US).contains("websocket")) {
            throw new IOException("bad ws handshake");
        }
        String accept = acceptKey(key);
        String response = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(response.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** 客户端：发送 Upgrade 请求并校验 101 与 Sec-WebSocket-Accept。 */
    static void connect(InputStream in /* 原始输入 */, OutputStream out /* 原始输出 */,
                        String host /* 服务端主机 */, int port /* 服务端端口 */) throws IOException {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String request = "GET / HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(request.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        String head = readHeader(in);
        String firstLine = head.split("\r\n", 2)[0];
        if (!firstLine.contains(" 101")) throw new IOException("ws rejected: " + firstLine);
        String accept = headerValue(head, "sec-websocket-accept");
        if (accept == null || !accept.equals(acceptKey(key))) throw new IOException("bad ws accept");
    }

    /** 计算 Sec-WebSocket-Accept = base64(sha1(key + GUID))。 */
    static String acceptKey(String key /* 客户端随机 key */) throws IOException {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("sha1 unavailable");
        }
    }

    /** 读到 HTTP 头结束（连续 \r\n\r\n）为止，返回整段头部文本。 */
    private static String readHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        while (true) {
            int b = in.read();
            if (b < 0) throw new IOException("handshake eof");
            buf.write(b);
            if (buf.size() > MAX_HEADER_BYTES) throw new IOException("handshake too large");
            byte[] arr = buf.toByteArray();
            int n = arr.length;
            if (n >= 4 && arr[n - 4] == '\r' && arr[n - 3] == '\n' && arr[n - 2] == '\r' && arr[n - 1] == '\n') break;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** 在头部文本里按名字取一行头的值（大小写不敏感），取不到返回 null。 */
    private static String headerValue(String head /* 头部文本 */, String name /* 头名小写 */) {
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) { // 第 0 行是请求/状态行
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().toLowerCase(java.util.Locale.US).equals(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }
}
