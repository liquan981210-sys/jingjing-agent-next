package fun.sdansku.jingjing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * 最小 RFC6455 帧层：只覆盖本机桥用到的文本收发、ping/pong 保活、close 关闭与分片拼接。
 *
 * 桥原来一行 JSON 一帧（NDJSON），现在改成一个 WebSocket 文本消息一帧；
 * 图片帧可达 2MB，所以必须支持 16 位与 64 位两种超长负载长度。
 */
final class WsFrame {
    /** 连续分片帧的操作码。 */
    private static final int OP_CONTINUATION = 0x0;
    /** 文本帧操作码（桥只发文本 JSON）。 */
    private static final int OP_TEXT = 0x1;
    /** 二进制帧操作码，按 UTF-8 文本处理（桥不用，但需接受以免对端误发）。 */
    private static final int OP_BINARY = 0x2;
    /** 关闭帧操作码。 */
    private static final int OP_CLOSE = 0x8;
    /** 心跳探测帧操作码。 */
    private static final int OP_PING = 0x9;
    /** 心跳应答帧操作码。 */
    private static final int OP_PONG = 0xA;
    /** 单条消息上限 4MB，覆盖 2MB 图片帧并留出 JSON 余量。 */
    private static final int MAX_MESSAGE_BYTES = 4 * 1024 * 1024;

    /** 底层输入流（与握手共用同一缓冲流，握手读掉的字节不会被重复读）。 */
    private final InputStream in;
    /** 底层输出流。 */
    private final OutputStream out;
    /** 客户端发往服务端必须加掩码；服务端发往客户端不加掩码（RFC6455 强制）。 */
    private final boolean maskOutbound;
    /** 写帧互斥锁：多线程写同一连接时保证帧边界不交错。 */
    private final Object writeLock = new Object();
    /** 客户端掩码密钥的随机源。 */
    private final SecureRandom random = new SecureRandom();

    /** 绑定已握手的流；maskOutbound 由调用方按角色传入。 */
    WsFrame(InputStream in /* 已握手输入流 */, OutputStream out /* 已握手输出流 */, boolean maskOutbound /* 本端是否客户端 */) {
        this.in = in;
        this.out = out;
        this.maskOutbound = maskOutbound;
    }

    /** 读一条完整文本消息；对端关闭或 EOF 返回 null；自动回 pong、拼接分片。 */
    String readMessage() throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream(512);
        boolean started = false;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) return null; // 连接已断
            boolean fin = (b0 & 0x80) != 0; // 是否消息结束帧
            int opcode = b0 & 0x0F; // 操作码低 4 位
            int b1 = in.read();
            if (b1 < 0) return null;
            boolean masked = (b1 & 0x80) != 0; // 对端是否加了掩码
            long len = b1 & 0x7F; // 负载长度（短形态）
            if (len == 126) {
                len = ((long) readByte() << 8) | readByte(); // 16 位长度
            } else if (len == 127) {
                len = 0; // 64 位长度
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            if (len < 0 || len > MAX_MESSAGE_BYTES) throw new IOException("ws frame too large");
            byte[] maskKey = null;
            if (masked) {
                maskKey = new byte[4];
                readFully(maskKey);
            }
            byte[] payload = new byte[(int) len];
            readFully(payload);
            if (masked) applyMask(payload, maskKey);
            if (opcode == OP_PING) {
                writeFrame(OP_PONG, payload); // 收到 ping 原样回 pong
                continue;
            }
            if (opcode == OP_PONG) continue; // 心跳应答，忽略
            if (opcode == OP_CLOSE) {
                try { writeFrame(OP_CLOSE, new byte[0]); } catch (IOException ignored) {}
                return null;
            }
            if (opcode == OP_TEXT || opcode == OP_BINARY) {
                started = true;
                message.write(payload);
            } else if (opcode == OP_CONTINUATION) {
                if (!started) throw new IOException("ws cont before start");
                message.write(payload);
            } else {
                throw new IOException("ws bad opcode " + opcode);
            }
            if (message.size() > MAX_MESSAGE_BYTES) throw new IOException("ws message too large");
            if (fin) break; // 非结束帧继续拼
        }
        return new String(message.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 发送一条文本消息；失败返回 false（连接视为不可用）。 */
    boolean writeText(String text /* 待发送 JSON 文本 */) {
        try {
            writeFrame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 主动发起关闭握手，尽力而为。 */
    void close() {
        try { writeFrame(OP_CLOSE, new byte[0]); } catch (IOException ignored) {}
    }

    /** 写一帧到连接；按角色决定是否加掩码。 */
    private void writeFrame(int opcode /* 操作码 */, byte[] payload /* 负载 */) throws IOException {
        synchronized (writeLock) {
            int len = payload.length;
            ByteArrayOutputStream head = new ByteArrayOutputStream(14);
            head.write(0x80 | opcode); // FIN=1
            if (maskOutbound) {
                if (len < 126) {
                    head.write(0x80 | len);
                } else if (len < 65536) {
                    head.write(0x80 | 126);
                    head.write((len >> 8) & 0xFF);
                    head.write(len & 0xFF);
                } else {
                    head.write(0x80 | 127);
                    for (int i = 7; i >= 0; i--) head.write((int) (((long) len >> (8 * i)) & 0xFF));
                }
                byte[] mask = new byte[4];
                random.nextBytes(mask);
                head.write(mask, 0, 4);
                out.write(head.toByteArray());
                byte[] masked = new byte[len];
                for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
                out.write(masked);
            } else {
                if (len < 126) {
                    head.write(len);
                } else if (len < 65536) {
                    head.write(126);
                    head.write((len >> 8) & 0xFF);
                    head.write(len & 0xFF);
                } else {
                    head.write(127);
                    for (int i = 7; i >= 0; i--) head.write((int) (((long) len >> (8 * i)) & 0xFF));
                }
                out.write(head.toByteArray());
                out.write(payload);
            }
            out.flush();
        }
    }

    /** 读一个字节，EOF 抛异常。 */
    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("ws eof");
        return b;
    }

    /** 读满指定字节，EOF 抛异常。 */
    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("ws eof");
            off += n;
        }
    }

    /** 按 4 字节掩码还原负载（与加掩码同一运算）。 */
    private void applyMask(byte[] payload, byte[] mask) {
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (payload[i] ^ mask[i & 3]);
    }
}
