package fun.sdansku.jingjing;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/**
 * 桥端口的对端识别与套接字小工具。
 *
 * 纯函数式的一小撮逻辑：判断是不是回环、安静关连接、按对端端口反查它属于哪个 UID。
 * 抽出来是因为 {@code /proc/net/tcp} 的解析与桥的连接生命周期无关，混在一起只会让主类变长。
 */
final class BridgeNet {
    /** 工具类不创建实例。 */
    private BridgeNet() {}

    /** 对端是否来自本机回环。 */
    static boolean loopback(Socket s /* 已接受的连接 */) {
        InetAddress a = s.getInetAddress();
        return a != null && a.isLoopbackAddress();
    }

    /** 关闭连接并吞掉关闭异常。 */
    static void closeQuietly(Socket s /* 待关闭连接 */) {
        try { s.close(); } catch (IOException ignored) {}
    }

    /**
     * 按对端端口反查 UID。
     * @return 对端 UID；-2 表示连预期 UID 都没有（拿不到微信包信息）；-1 表示表里没找到这条连接
     */
    static int peerUid(int peerPort /* 对端端口 */, int expectedUid /* 预期的微信 UID */, int localPort /* 本机监听端口 */) {
        if (expectedUid < 0) return -2;
        for (String path : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader(path));
                r.readLine();
                String line;
                while ((line = r.readLine()) != null) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length < 8) continue;
                    if (port(f[1]) != peerPort || port(f[2]) != localPort) continue;
                    try { return Integer.parseInt(f[7]); } catch (NumberFormatException e) { return -2; }
                }
            } catch (Throwable ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (IOException ignored) {}
            }
        }
        return -1;
    }

    /** 解析 {@code addr:port} 里的十六进制端口。 */
    private static int port(String address /* /proc 行里的地址字段 */) {
        int i = address.lastIndexOf(':');
        if (i < 0) return -1;
        try { return Integer.parseInt(address.substring(i + 1), 16); } catch (NumberFormatException e) { return -1; }
    }
}