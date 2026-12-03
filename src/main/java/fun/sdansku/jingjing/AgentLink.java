package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * 对外的「第二块大脑」通道：127.0.0.1:38998。
 *
 * 与 BridgeServer(38999) 的区别：38999 是微信进程里的 hook 连进来的内部通道，
 * 只能有那一条连接；38998 是给人看的、给外部 agent（MaiBot 等）用的通道，
 * 由外部程序主动连进来，握手校验 token 后：
 *   - 微信入站消息以 {"t":"msg"} 帧推送出去
 *   - 外部回的 {"t":"send"} / {"t":"img"} 帧转成 bridge 的出站调用
 *
 * 只在 files/brain.mode 内容为 "maibot" 时才把消息改投到这条通道，
 * 否则一切照旧走本地 ReplyEngine。这样开关是文件级的，root 下改一个字节即可，
 * 不用重新编译，也不用在设置页里翻。
 */
final class AgentLink {
    interface Host {
        /** 按原消息 id 回一条文本（走 hook 的引用回复链）。 */
        boolean sendReply(String id, String text);

        /** 往指定会话发图；b64 不带 data: 前缀。 */
        boolean sendImage(String id, String talker, String b64, boolean raw);

        /** 没有可引用的原消息时，直接往会话丢一条短句（hook 的 say 帧，最长 200 字）。 */
        boolean sendSay(String talker, String text);

        /** 状态栏文案。 */
        void status(String text);
    }

    static final String TAG = "JingjingAgentLink";
    static final String HOST = "127.0.0.1";
    static final int PORT = 38998;
    static final String TOKEN_FILE = "agentlink.token";
    static final String MODE_FILE = "brain.mode";
    static final String MODE_VALUE = "maibot";

    private static final int TOKEN_BYTES = 32;
    private static final long AUTH_TIMEOUT_MS = 10_000L;

    private final Context context;
    private final Host host;
    private final SecureRandom random = new SecureRandom();
    private final Object writeLock = new Object();

    private static final int QUEUE_MAX = 32;
    private static final long QUEUE_TTL_MS = 120_000L;

    private static final class Pending {
        final long ts;
        final String json;

        Pending(long ts, String json) {
            this.ts = ts;
            this.json = json;
        }
    }

    /** 外部大脑暂时不在时先存着，避免「开机那几十秒」的消息被本地引擎抢答。 */
    private final java.util.ArrayDeque<Pending> pending = new java.util.ArrayDeque<>();

    /** 握手密钥的读写与比较统一走 BridgeToken。 */
    private volatile BridgeToken token;
    private volatile Socket client;
    private volatile BufferedWriter clientOut;
    private volatile boolean authed;
    private volatile boolean stopping;
    /** 最近一次收到帧的时间，用来判断当前会话是否还活着。 */
    private volatile long lastFrameAt;
    /**
     * talker -> 该会话最近一条入站消息 id。
     *
     * 外部大脑回消息时通常只带会话（talker），拿不到原始 msgid；有了这张表就能走
     * hook 的「回复某条消息」链路（引用、@ 都靠它），而不是硬造一条新消息。
     */
    private final java.util.LinkedHashMap<String, String> lastInbound =
            new java.util.LinkedHashMap<String, String>(64, 0.75f, false) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                    return size() > 64;
                }
            };
    private long modeCacheAt;
    private String modeCache = "";
    private ServerSocket server;
    private Thread serverThread;

    AgentLink(Context context, Host host) {
        this.context = context.getApplicationContext();
        // 握手密钥复用桥那套读写与常数时间比较，只是换成外部大脑自己的文件名。
        this.token = new BridgeToken(this.context, TOKEN_FILE);
        this.host = host;
    }

    void start() {
        token.load();
        serverThread = new Thread(this::serve, "jingjing-agent-link");
        serverThread.setDaemon(true);
        serverThread.start();
        Log.i(TAG, "agent link listening " + HOST + ":" + PORT + " auth=" + (!token.ready() ? "off" : "on"));
    }

    boolean isAuthedConnected() {
        return authed && client != null && !client.isClosed();
    }

    boolean hasToken() {
        return !!token.ready();
    }

    /** files/brain.mode 是否为 "maibot"；按 mtime 缓存，避免每条消息都读盘。 */
    boolean modeEnabled() {
        File f = new File(context.getFilesDir(), MODE_FILE);
        long mtime = f.lastModified();
        if (mtime == modeCacheAt && modeCache != null) return MODE_VALUE.equals(modeCache);
        String value = "";
        try {
            if (f.exists()) {
                byte[] buf = new byte[32];
                FileInputStream in = new FileInputStream(f);
                try {
                    int n = in.read(buf);
                    if (n > 0) value = new String(buf, 0, n, "UTF-8").trim();
                } finally {
                    in.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "mode read fail " + e.getClass().getSimpleName());
        }
        modeCacheAt = mtime;
        modeCache = value;
        return MODE_VALUE.equals(value);
    }

    /**
     * 是否应当把这条消息交给外部 agent。
     *
     * 只看 brain.mode：一旦切成 maibot，本地引擎就彻底让位。
     * 外部暂时没连上时消息进队列等它，而不是回落到本地模型——
     * 否则开机那几十秒会出现「一个消息两个人格都接」。
     */
    boolean canForward() {
        return modeEnabled();
    }

    /** 把积压的入站消息按序写出去；连接没建立时什么也不做。 */
    private void flushPending() {
        if (!isAuthedConnected()) return;
        synchronized (pending) {
            while (!pending.isEmpty()) {
                Pending item = pending.peek();
                if (System.currentTimeMillis() - item.ts > QUEUE_TTL_MS) {
                    pending.poll();
                    Log.i(TAG, "pending expired, dropped");
                    continue;
                }
                if (!write(item.json)) return;
                pending.poll();
            }
        }
    }

    private void enqueue(String json) {
        synchronized (pending) {
            while (pending.size() >= QUEUE_MAX) pending.poll();
            pending.add(new Pending(System.currentTimeMillis(), json));
            if (pending.size() == 1) {
                Log.i(TAG, "agent link down, holding inbound message until it connects");
            }
        }
        flushPending();
    }

    /**
     * 推送一条微信入站消息。
     *
     * @param imageData "data:image/jpeg;base64,..." 形式，可为 null
     * @return true 表示已写进通道（调用方应就此 return，别再走本地引擎）
     */
    boolean deliver(String id, String account, String talker, String sender, String nick, String text,
                    String imageData, boolean atSelf) {
        if (!modeEnabled()) return false;
        JSONObject frame = new JSONObject();
        try {
            frame.put("t", "msg");
            frame.put("id", id == null ? "" : id);
            frame.put("account", account == null ? "" : account);
            frame.put("talker", talker == null ? "" : talker);
            frame.put("isGroup", talker != null && talker.endsWith("@chatroom"));
            frame.put("sender", sender == null ? "" : sender);
            frame.put("nick", nick == null ? "" : nick);
            frame.put("text", cleanText(text));
            frame.put("ts", System.currentTimeMillis());
            frame.put("atSelf", atSelf);
            if (imageData != null && !imageData.isEmpty()) {
                JSONArray imgs = new JSONArray();
                JSONObject img = new JSONObject();
                int comma = imageData.indexOf("base64,");
                String mime = "image/jpeg";
                String b64 = imageData;
                if (imageData.startsWith("data:") && comma > 5) {
                    mime = imageData.substring(5, comma);
                    b64 = imageData.substring(comma + 7);
                }
                img.put("mime", mime);
                img.put("b64", b64);
                imgs.put(img);
                frame.put("imgs", imgs);
            } else {
                frame.put("imgs", new JSONArray());
            }
            if (talker != null && !talker.isEmpty() && id != null && !id.isEmpty()) {
                synchronized (lastInbound) {
                    lastInbound.put(talker, id);
                }
            }
            enqueue(frame.toString());
            return true;
        } catch (Exception e) {
            Log.w(TAG, "deliver fail " + e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean write(String line) {
        synchronized (writeLock) {
            BufferedWriter out = clientOut;
            if (out == null || !authed) return false;
            try {
                out.write(line);
                out.write('\n');
                out.flush();
                return true;
            } catch (IOException e) {
                Log.i(TAG, "write fail " + e.getClass().getSimpleName());
                drop();
                return false;
            }
        }
    }

    private void drop() {
        authed = false;
        Socket s = client;
        client = null;
        synchronized (writeLock) {
            clientOut = null;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    void stop() {
        stopping = true;
        drop();
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {}
        if (serverThread != null) serverThread.interrupt();
        Log.i(TAG, "agent link stopped");
    }

    // ---------------- 服务端 ----------------

    private void serve() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(HOST, PORT), 4);
            server = ss;
            while (!stopping) {
                Socket socket;
                try {
                    socket = ss.accept();
                } catch (IOException e) {
                    if (stopping) break;
                    continue;
                }
                // 每条连接独立线程：旧连接僵死时（宿主机房进程被杀、网络半开）
                // 不能把 accept 循环堵住，否则新连接只能堆在 backlog 里等。
                final Socket accepted = socket;
                Thread worker = new Thread(new Runnable() {
                    @Override public void run() {
                        attach(accepted);
                    }
                }, "jingjing-agent-link-conn");
                worker.setDaemon(true);
                worker.start();
            }
        } catch (Exception e) {
            Log.w(TAG, "serve fail " + e.getClass().getSimpleName());
        }
    }

    private void attach(Socket socket) {
        BufferedReader in = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout((int) AUTH_TIMEOUT_MS);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));

            String first = in.readLine();
            if (first == null) {
                closeQuietly(socket);
                return;
            }
            JSONObject hello;
            try {
                hello = new JSONObject(first);
            } catch (Exception e) {
                Log.w(TAG, "auth_fail reason=bad_hello");
                closeQuietly(socket);
                return;
            }
            if (!"hello".equals(hello.optString("t", ""))) {
                Log.w(TAG, "auth_fail reason=not_hello");
                closeQuietly(socket);
                return;
            }
            if (!token.ready() || !BridgeToken.equals(token.value(), hello.optString("tok", ""))) {
                Log.w(TAG, "auth_fail reason=mismatch peer=" + socket.getPort());
                closeQuietly(socket);
                return;
            }

            // 已有客户端且在活跃（最近 15 秒有帧）就拒绝新来的。
            // 宿主被强杀会留下孤儿 runner，它们会不停重连；不能让它们把正常会话顶掉，
            // 否则两边互相接管，形成每 5 秒一次的握手风暴。
            Socket active = client;
            if (active != null && active != socket && !active.isClosed()
                    && System.currentTimeMillis() - lastFrameAt < 15_000L) {
                Log.i(TAG, "reject duplicate client peer=" + socket.getPort());
                closeQuietly(socket);
                return;
            }

            drop();
            socket.setSoTimeout(0);
            client = socket;
            synchronized (writeLock) {
                clientOut = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), "UTF-8"));
            }
            authed = true;
            lastFrameAt = System.currentTimeMillis();
            Log.i(TAG, "auth_ok peer=" + socket.getPort());
            host.status("外部大脑已连接 · " + hello.optString("client", "agent"));
            write("{\"t\":\"ready\",\"port\":" + PORT + "}");
            flushPending();

            String line;
            while (!stopping && (line = in.readLine()) != null) {
                lastFrameAt = System.currentTimeMillis();
                handle(line);
            }
        } catch (java.net.SocketTimeoutException e) {
            Log.w(TAG, "auth_fail reason=timeout");
        } catch (Exception e) {
            Log.i(TAG, "conn end " + e.getClass().getSimpleName());
        } finally {
            if (client == socket) {
                drop();
                host.status("外部大脑已断开，回到本地引擎判断");
            } else {
                closeQuietly(socket);
            }
        }
    }

    /** 外部大脑通道的实时门禁：现读配置，桥状态由底层发送返回值体现。 */
    private boolean liveSendAllowed(String talker /* 目标会话 */) {
        return LiveSendGate.allowed(
                context.getSharedPreferences("agent_config", Context.MODE_PRIVATE), talker, true);
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException ignored) {}
    }

    private void handle(String line) {
        JSONObject o;
        try {
            o = new JSONObject(line);
        } catch (Exception e) {
            return;
        }
        String type = o.optString("t", "");
        if ("send".equals(type)) {
            String talker = o.optString("talker", "");
            String text = o.optString("text", "");
            String id = o.optString("id", "");
            if (id.isEmpty()) id = lastIdOf(talker);
            boolean ok;
            if (!liveSendAllowed(talker)) {
                // 外部大脑的请求也要过当下配置：关掉总开关或撤了白名单就不能再发。
                Log.i(TAG, "agent_send_denied talker=" + (talker.isEmpty() ? "?" : talker));
                ok = false;
            } else if (text.isEmpty()) {
                ok = false;
            } else if (id.isEmpty()) {
                ok = host.sendSay(talker, text);
            } else {
                ok = host.sendReply(id, text);
            }
            ack(o.optString("rid", id), ok);
            return;
        }
        if ("img".equals(type)) {
            String talker = o.optString("talker", "");
            String id = o.optString("id", "");
            if (id.isEmpty()) id = lastIdOf(talker);
            String b64 = o.optString("b64", "");
            boolean raw = o.optBoolean("raw", false);
            boolean ok = liveSendAllowed(talker) && !b64.isEmpty() && !id.isEmpty()
                    && host.sendImage(id, talker, b64, raw);
            if (!ok && !b64.isEmpty()) Log.i(TAG, "agent_img_denied talker=" + (talker.isEmpty() ? "?" : talker));
            ack(o.optString("rid", id), ok);
            return;
        }
        if ("ping".equals(type)) {
            write("{\"t\":\"pong\"}");
        }
    }

    /**
     * 去掉鲸鲸 hook 在群消息里塞的标记（\u0001NOAT\u0001 / \u0001AT\u0001 等）。
     *
     * 这些标记是给本地引擎判「有没有点我」用的，直接送给外部 agent 会变成乱码，
     * 还会污染麦麦的历史记忆。
     */
    private static String cleanText(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(text.length());
        boolean inMark = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u0001') {
                inMark = !inMark;
                continue;
            }
            if (!inMark) sb.append(c);
        }
        return sb.toString().trim();
    }

    private String lastIdOf(String talker) {
        if (talker == null || talker.isEmpty()) return "";
        synchronized (lastInbound) {
            String id = lastInbound.get(talker);
            return id == null ? "" : id;
        }
    }

    private void ack(String id, boolean ok) {
        if (id == null || id.isEmpty()) return;
        try {
            JSONObject o = new JSONObject();
            o.put("t", "ack");
            o.put("id", id);
            o.put("ok", ok);
            write(o.toString());
        } catch (Exception ignored) {}
    }

}