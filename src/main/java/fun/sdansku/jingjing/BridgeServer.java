package fun.sdansku.jingjing;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Loopback TCP server on 127.0.0.1:38999 for the WeChat hook.
 * Every connection must present the 32-byte hex secret from files/bridge.token
 * in its first "hello" frame before any cfg, msg or send frame is accepted.
 */
final class BridgeServer {
    interface Listener {
        void onAuthedHello(String wxver, String state, String nick, String account);
        void onChatObserved(String talker);
        void onSentAck(String id, boolean queued, String state);
        /** 第 2 步：真正入队后的回执，给日志面板记「发送 →」用（提交那一刻不算发出）。 */
        default void onSentResult(String id, boolean queued, long elapsedMs, String text) {}
        void onInboundFrame(JSONObject frame, boolean isImage);
        void onContactsResult(JSONObject frame);
        void onEmojiList(JSONObject frame);
        /** 群聊里刚提示「图在路上」时上报，供后续等图解码。 */
        default void onImagePending(String talker) {}
        /** 表情结构探针的回包，仅诊断用。 */
        default void onEmojiProbe(JSONObject frame) {}
        /** 表情原图字节的回包，仅诊断用。 */
        default void onEmojiBlob(JSONObject frame) {}
        /** 第 1 层：hook 侧 db_query 的回包（历史 / 群成员）。 */
        default void onDbResult(JSONObject frame) {}
        /** 第 2 层：撤回结果。 */
        default void onRevokeResult(String id, String talker, boolean ok, String state) {}
        /** 第 2 层：原生 @ 发送结果（给日志面板）。 */
        default void onAtResult(String talker, String user, String text, boolean ok) {}
        /** hook 侧主动上报的事件帧（t=event），如「对方撤回」message.recall。 */
        default void onEventFrame(JSONObject frame) {}
        void onDisconnected();
    }

    static final String HOST = "127.0.0.1";
    static final int PORT = 38999;
    /**
     * 微信侧 newsync 心跳的默认间隔（秒）：全项目唯一默认值来源。
     * MainActivity 的设置页 /status 与写配置、以及 WechatHook.syncIntervalMs 都必须跟它一致，
     * 以前写成 10/30/注释 30 三份，改一个地方就对不上。
     */
    static final int DEFAULT_SYNC_HEARTBEAT_SEC = 10;
    static final String TAG = "JingjingBridge";
    /** 密钥文件名，BridgeToken 与设置页同步都用它。 */
    static final String TOKEN_FILE = "bridge.token";
    private static final long AUTH_TIMEOUT_MS = 10_000L;

    private final Context context;
    private final Listener listener;
    /** 业务提交层：所有发往微信的帧从这里排队并做代次绑定。 */
    private final BridgeTx tx = new BridgeTx(this);
    /** 保护 client 字段的锁；提交层也用它取当前连接。 */
    final Object clientLock = new Object();

    private int wechatUid = -1;
    private boolean uidReported;
    /** 握手密钥的读写与比较全在 BridgeToken 里。 */
    private final BridgeToken token;
    /** 当前已接受（可能尚未握手）的连接；换连接时代次随之推进。 */
    volatile Client client;
    private volatile ServerSocket server;
    private volatile boolean stopping;
    private boolean bindComplained;
    /** 当前活动的桥实例（供 fetch_file 工具按名取文件时回调）。 */
    static volatile BridgeServer ACTIVE;
    /** 待响应的「按名取文件」请求：req → future。 */
    private final java.util.Map<String, java.util.concurrent.CompletableFuture<JSONObject>> pendingFiles = new java.util.concurrent.ConcurrentHashMap<>();
    private Thread serverThread;

    /** 一条已接受的连接；握手成功前不接受任何业务帧。 */
    static final class Client {
        /** 底层 TCP 连接；读线程与写线程共用。 */
        final Socket socket;
        /** WebSocket 帧层；承载原来的一行一帧 JSON。 */
        final WsFrame ws;
        volatile boolean dead;
        volatile boolean authed;
        volatile boolean authLogged;

        /** 构造即完成服务端 WS 握手；握手失败抛 IOException，由 attach 关闭连接。 */
        Client(Socket socket) throws IOException {
            this.socket = socket;
            java.io.InputStream in = new java.io.BufferedInputStream(socket.getInputStream());
            java.io.OutputStream out = new java.io.BufferedOutputStream(socket.getOutputStream());
            WsHandshake.accept(in, out);
            this.ws = new WsFrame(in, out, false);
        }

        /** 把一帧写进这条连接；失败即标记连接死亡。 */
        boolean write(String frame) {
            if (dead) return false;
            if (!ws.writeText(frame)) {
                dead = true;
                Log.i(TAG, "write failed ws");
                return false;
            }
            return true;
        }

        /** 关闭连接并标记死亡，重复调用无害。 */
        void close() {
            dead = true;
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    BridgeServer(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        try {
            wechatUid = this.context.getPackageManager().getApplicationInfo("com.tencent.mm", 0).uid;
        } catch (Exception ignored) {}
        token = new BridgeToken(this.context);
    }

    /** 加载密钥并启动监听线程。 */
    void start() {
        token.load();
        Log.i(TAG, "service created; expectedUid=" + wechatUid
                + " listening=" + HOST + ":" + PORT
                + " auth=" + (!token.ready() ? "off" : "on"));
        serverThread = new Thread(this::serve, "jingjing-bridge-server");
        ACTIVE = this;
        serverThread.setDaemon(true);
        serverThread.start();
    }

    /** 停止监听、关闭在途连接与提交线程。 */
    void stop() {
        stopping = true;
        Client c;
        synchronized (clientLock) {
            c = client;
            client = null;
        }
        if (c != null) c.close();
        ServerSocket ss = server;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) {}
        }
        if (serverThread != null) serverThread.interrupt();
        tx.stop();
        if (ACTIVE == this) ACTIVE = null;
    }

    /** 密钥是否已就绪；未就绪时一律拒绝连接。 */
    boolean hasToken() {
        return !!token.ready();
    }

    /** 当前是否有已握手且仍活着的连接。 */
    boolean isAuthedConnected() {
        Client c;
        synchronized (clientLock) { c = client; }
        return c != null && c.authed && !c.dead;
    }

    /** 重新从磁盘读取密钥（设置页同步后调用）。 */
    void reloadToken() {
        token.load();
    }



    /** 监听回环端口；非回环或对端 UID 不符的直接拒绝，出错就每三秒重试。 */
    private void serve() {
        while (!stopping) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName(HOST), PORT), 4);
                server = ss;
                bindComplained = false;
                Log.i(TAG, "listening on " + HOST + ":" + PORT);
                while (!stopping) {
                    Socket s = ss.accept();
                    if (!BridgeNet.loopback(s)) {
                        Log.w(TAG, "rejected non-loopback peer " + s.getRemoteSocketAddress());
                        BridgeNet.closeQuietly(s);
                        continue;
                    }
                    int uid = BridgeNet.peerUid(s.getPort(), wechatUid, PORT);
                    if (uid >= 0 && uid != wechatUid) {
                        if (!uidReported) {
                            uidReported = true;
                            Log.w(TAG, "rejected peer uid=" + uid + " expected=" + wechatUid);
                        }
                        BridgeNet.closeQuietly(s);
                        continue;
                    }
                    if (uid < 0) {
                        // 取不到对端 UID（/proc/net/tcp 权限、监听方式或 Android 版本差异）时
                        // 不改变放行结果——回环 + token 仍是强制门；但必须留下可观测记录，
                        // 免得这一层校验悄无声息地一直是空的。
                        // uid==-2：连预期 UID 都没有（拿不到微信包信息）；uid==-1：tcp 表里没找到这条连接。
                        Log.w(TAG, "peer_uid_unavailable uid=" + uid
                                + " reason=" + (uid == -2 ? "no_expected_uid" : "not_found_in_proc")
                                + " peer=" + s.getRemoteSocketAddress()
                                + " local=" + s.getLocalPort()
                                + " · 放行（仅 token 校验，loopback=" + BridgeNet.loopback(s) + "）");
                    }
                    attach(s);
                }
            } catch (Throwable e) {
                if (!stopping && !bindComplained) {
                    bindComplained = true;
                    Log.w(TAG, "server loop: " + e.getClass().getSimpleName() + " · 每 3000ms 重试");
                }
            } finally {
                server = null;
                if (ss != null) try { ss.close(); } catch (IOException ignored) {}
            }
            if (stopping) return;
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        }
    }


    /** 接受一条连接：换掉旧连接、推进代次、起读线程，并挂握手超时。 */
    private void attach(Socket s) {
        if (!token.ready()) {
            Log.w(TAG, "auth_fail reason=no_token peer=" + s.getPort());
            BridgeNet.closeQuietly(s);
            return;
        }
        Client next;
        try {
            s.setSoTimeout(10_000); // 握手期间用短超时，避免异常客户端拖住 accept
            next = new Client(s);   // 构造内部完成服务端 WS 握手
            s.setSoTimeout(90_000); // 握手成功后放宽到读帧超时
        } catch (IOException e) { BridgeNet.closeQuietly(s); return; }
        Client old;
        synchronized (clientLock) {
            old = client;
            client = next;
        }
        // 新连接即新一代：上一代排队中的业务帧一律作废，绝不再写到这条新连接上。
        tx.nextEpoch("");
        if (old != null) {
            Log.i(TAG, "replacing previous hook connection");
            old.close();
        }
        ackTimer.postDelayed(() -> {
            if (!next.authed && client == next) {
                Log.w(TAG, "auth_timeout peer=" + s.getPort());
                dropClient(next);
            }
        }, AUTH_TIMEOUT_MS);
        Thread rt = new Thread(() -> readLoop(next), "jingjing-bridge-client");
        rt.setDaemon(true);
        rt.start();
    }

    /** 握手中用到的超时计时；仅服务于这里，不参与业务提交。 */
    private final Handler ackTimer = new Handler(Looper.getMainLooper());

    /** 逐行读取对端帧并分发；连接结束时清理并在需要时通知断线。 */
    private void readLoop(Client c) {
        try {
            String line;
            while ((line = c.ws.readMessage()) != null) {
                if (!line.isEmpty()) onFrame(c, line);
            }
        } catch (Throwable ignored) {
        } finally {
            // Do not keep half-dead sockets around: when the peer closes its side,
            // retire the connection cleanly so the next connect starts fresh.
            boolean wasCurrent = dropClient(c);
            if (wasCurrent) {
                Log.i(TAG, "hook connection ended");
                if (c.authed) listener.onDisconnected();
            } else {
                Log.i(TAG, "stale hook connection closed");
            }
        }
    }

    /** 退役指定连接；只有它是当前连接时才清理在途等待。 */
    boolean dropClient(Client c) {
        boolean removed;
        synchronized (clientLock) {
            removed = (client == c);
            if (removed) client = null;
        }
        c.close();
        // 只有当前活跃连接断开才清理在途请求；旧连接的 readLoop 退出绝对不能打断新连接
        if (removed) tx.onConnectionLost();
        return removed;
    }

    /** 换连接或同连接重新握手时推进代次，使旧代次排队帧失效。 */
    private void nextEpoch(String account) { tx.nextEpoch(account); }

    /** 当前已鉴权连接，供控制帧与提交层取用。 */
    Client currentClient() {
        synchronized (clientLock) { return client; }
    }

    /** 供 fetch_file 工具调用：向微信侧按文件名取文件，阻塞等回包（超时返回 null）。 */
    static JSONObject requestFileActive(String name /* 文件名 */, long timeoutMs /* 等待上限 */) {
        BridgeServer b = ACTIVE;
        return b == null ? null : b.requestFile(name, timeoutMs);
    }

    /** 向当前微信连接发一条 file_req，等对应的 file 回包；失败/超时返回 null。 */
    JSONObject requestFile(String name /* 文件名 */, long timeoutMs /* 等待上限 */) {
        Client c = currentClient();
        if (c == null || !c.authed) return null;
        String req = "f" + System.currentTimeMillis() + java.util.concurrent.ThreadLocalRandom.current().nextInt(1000);
        java.util.concurrent.CompletableFuture<JSONObject> f = new java.util.concurrent.CompletableFuture<>();
        pendingFiles.put(req, f);
        try {
            JSONObject q = new JSONObject();
            q.put("t", "file_req");
            q.put("req", req);
            q.put("name", name == null ? "" : name);
            if (!c.write(q.toString())) return null;
            return f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return null;
        } finally {
            pendingFiles.remove(req);
        }
    }

    /** 应用上下文，供提交层读取本地配置。 */
    Context appContext() { return context; }

    /** 解析一帧并交给监听方；未握手的连接只允许 hello。 */
    private void onFrame(Client c, String line) {
        JSONObject o;
        try { o = new JSONObject(line); } catch (Throwable t) { return; }
        String type = o.optString("t", "");
        if ("hello".equals(type)) {
            if (!c.authed) {
                if (!token.ready()) {
                    Log.w(TAG, "auth_fail reason=no_token");
                    dropClient(c);
                    return;
                }
                if (!BridgeToken.equals(token.value(), o.optString("tok", ""))) {
                    Log.w(TAG, "auth_fail reason=mismatch peer=" + c.socket.getPort());
                    dropClient(c);
                    return;
                }
                c.authed = true;
                Log.i(TAG, "auth_ok peer=" + c.socket.getPort());
            }
            // 同一连接重新上报账号也视为新一代：上一代排队帧不得写到新账号下。
            nextEpoch(o.optString("account", ""));
            listener.onAuthedHello(o.optString("wxver", ""), o.optString("state", "微信连接已建立"),
                    o.optString("nick", ""), o.optString("account", ""));
            return;
        }
        if (!c.authed) {
            if (!c.authLogged) {
                c.authLogged = true;
                Log.w(TAG, "auth_wait first_frame=" + type + " peer=" + c.socket.getPort());
            }
            return;
        }
        if ("file".equals(type)) {
            // 微信侧把文件字节（base64）传回：既可能是主动推送，也可能是 fetch_file 的回包
            String req /* 请求号（回包才有） */ = o.optString("req", "");
            if (!req.isEmpty()) {
                java.util.concurrent.CompletableFuture<JSONObject> f = pendingFiles.remove(req);
                if (f != null) f.complete(o);
            }
            String saved /* 落盘后的文件名 */ = AgentFiles.saveIncoming(context,
                    o.optString("name", "file"), o.optString("b64", ""));
            if (!saved.isEmpty()) Log.i(TAG, "incoming_file saved=" + saved);
            return;
        }
        if ("chat".equals(type)) {
            listener.onChatObserved(o.optString("talker", ""));
            return;
        }
        if ("event".equals(type)) {
            listener.onEventFrame(o);
            return;
        }
        if ("sent".equals(type)) {
            String ackId = o.optString("id", "");
            java.util.concurrent.CompletableFuture<JSONObject> waiting = tx.pollPendingPat(ackId);
            if (waiting != null) { waiting.complete(o); return; }
            boolean queued = o.optBoolean("queued", false);
            tx.clearAwaitingAck(ackId);
            Log.i(TAG, "send_result id=" + ackId + " queued=" + queued);
            listener.onSentAck(ackId, queued, o.optString("state", "发送状态更新"));
            return;
        }
        if ("contacts".equals(type)) {
            listener.onContactsResult(o);
            return;
        }
        if ("emoji_list".equals(type)) {
            listener.onEmojiList(o);
            return;
        }
        if ("img_pending".equals(type)) {
            listener.onImagePending(o.optString("talker", ""));
            return;
        }
        if ("emoji_probe".equals(type)) {
            listener.onEmojiProbe(o);
            return;
        }
        if ("emoji_blob".equals(type)) {
            listener.onEmojiBlob(o);
            return;
        }
        if ("revoke_result".equals(type)) {
            listener.onRevokeResult(o.optString("id", ""), o.optString("talker", ""),
                    o.optBoolean("ok", false), o.optString("state", ""));
            return;
        }
        if ("db_result".equals(type)) {
            String req = o.optString("req", "");
            java.util.concurrent.CompletableFuture<JSONObject> waiting = tx.pollPendingDb(req);
            if (waiting != null) waiting.complete(o);
            listener.onDbResult(o);
            return;
        }
        if ("emoji".equals(type) || "pat".equals(type)) {
            listener.onInboundFrame(o, false);
            return;
        }
        boolean isVoice = "voice".equals(type);
        if (isVoice) {
            listener.onInboundFrame(o, false);
            return;
        }
        boolean isImage = "img".equals(type);
        if ("msg".equals(type) || isImage) {
            listener.onInboundFrame(o, isImage);
        }
    }

    /** 推送配置帧；控制帧随当前连接走，不绑定业务账号。 */
    void pushCfg(boolean enabled /* 总开关 */, String allow /* 白名单原文 */, boolean img /* 收图开关 */,
                 boolean voice /* 收语音开关 */, boolean emoji /* 收表情开关 */, boolean pat /* 拍一拍开关 */,
                 boolean patBack /* 回拍开关 */, boolean keepAlive /* 保活开关 */, boolean quoteReply /* 引用开关 */,
                 int patBackChance /* 回拍概率 */, int replyDelayMin /* 延迟下限秒 */, int replyDelayMax /* 延迟上限秒 */) {
        tx.pushCfg(enabled, allow, img, voice, emoji, pat, patBack, keepAlive, quoteReply,
                patBackChance, replyDelayMin, replyDelayMax);
    }

    /** 诊断：拉表情样本，只读。 */
    boolean requestEmojiProbe(String req /* 请求号 */) { return tx.requestEmojiProbe(req); }

    /** 原生 @ 文本。 */
    boolean sendAt(String id /* 消息键 */, String talker /* 会话 */, String user /* 被点名者 */, String text /* 正文 */) {
        return tx.sendAt(id, talker, user, text);
    }

    /** 同步原生 @，等 sent ack。 */
    boolean sendAtSync(String id /* 消息键 */, String talker /* 会话 */, String user /* 被点名者 */,
                       String text /* 正文 */, long timeoutMs /* 等待上限 */) {
        return tx.sendAtSync(id, talker, user, text, timeoutMs);
    }

    /** 诊断：@ 格式探针，只读。 */
    boolean requestAtProbe() { return tx.requestAtProbe(); }

    /** 同步拍一拍，等 sent ack。 */
    boolean sendPatSync(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */, long timeoutMs /* 等待上限 */) {
        return tx.sendPatSync(id, talker, user, timeoutMs);
    }

    /** 撤回本会话最后一条。 */
    boolean revokeLast(String id /* 消息键 */, String talker /* 会话 */) { return tx.revokeLast(id, talker); }

    /** 只读库查询，同步等结果。 */
    JSONObject requestDbQuery(String kind /* 查询类型 */, String talker /* 目标会话 */, String keyword /* 关键词 */,
                              int limit /* 条数 */, long timeoutMs /* 等待上限 */) {
        return tx.requestDbQuery(kind, talker, keyword, limit, timeoutMs);
    }

    /** 诊断：取表情原图。 */
    boolean requestEmojiBlob(String req /* 请求号 */, String md5 /* 素材标识 */) { return tx.requestEmojiBlob(req, md5); }

    /** 诊断：拉收藏表情清单。 */
    boolean requestEmojiList() { return tx.requestEmojiList(); }

    /** 拍一拍。 */
    boolean sendPat(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */) {
        return tx.sendPat(id, talker, user);
    }

    /** 发表情。 */
    boolean sendEmoji(String id /* 消息键 */, String talker /* 会话 */, String md5 /* 素材标识 */) {
        return tx.sendEmoji(id, talker, md5);
    }

    /** 诊断：拉联系人清单。 */
    boolean requestContacts() { return tx.requestContacts(); }

    /** 发语音。 */
    boolean sendVoice(String id /* 消息键 */, String talker /* 会话 */, String pcmB64 /* 音频载荷 */,
                      int sampleRate /* 采样率 */, int durationMs /* 时长毫秒 */) {
        return tx.sendVoice(id, talker, pcmB64, sampleRate, durationMs);
    }

    /** 发图片。 */
    boolean sendImage(String id /* 消息键 */, String talker /* 会话 */, String b64 /* 图片载荷 */, boolean isRaw /* 原图标志 */) {
        return tx.sendImage(id, talker, b64, isRaw);
    }

    /** 独立短句（占位句）；微信侧不回 ack，不得据此认定正文送达。 */
    boolean sendSay(String id /* 消息键 */, String talker /* 会话 */, String text /* 正文 */) {
        return tx.sendSay(id, talker, text);
    }

    boolean sendFile(String id /* 消息键 */, String talker /* 会话 */, String filename /* 文件名 */, String b64 /* Base64 内容 */) {
        return tx.sendFile(id, talker, filename, b64);
    }

    /** 正文文本；写出后登记待回执。 */
    boolean sendReply(String id /* 消息键 */, String text /* 正文 */) { return tx.sendReply(id, text); }
}