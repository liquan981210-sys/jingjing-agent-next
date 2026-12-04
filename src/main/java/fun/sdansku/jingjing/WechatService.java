package fun.sdansku.jingjing;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;

/**
 * Thin Android foreground service hosting the 38999 loopback bridge,
 * message pipeline and serial LLM reply engine.
 */
public final class WechatService extends Service implements UiSendActions.Host {
    static final String ACTION_PUSH_CFG = "fun.sdansku.jingjing.ACTION_PUSH_CFG";
    static final String ACTION_PROBE_SILICON = "fun.sdansku.jingjing.ACTION_PROBE_SILICON";
    static final String ACTION_TEST_MEDIA = "fun.sdansku.jingjing.ACTION_TEST_MEDIA";
    static final String ACTION_RELOAD_TOKEN = "fun.sdansku.jingjing.ACTION_RELOAD_TOKEN";
    static final String ACTION_FETCH_CONTACTS = "fun.sdansku.jingjing.ACTION_FETCH_CONTACTS";
    static final String ACTION_CONTACTS_READY = "fun.sdansku.jingjing.ACTION_CONTACTS_READY";
    static final String ACTION_SEND_MEDIA = "fun.sdansku.jingjing.ACTION_SEND_MEDIA";
    static final String ACTION_FETCH_EMOJI = "fun.sdansku.jingjing.ACTION_FETCH_EMOJI";
    static final String ACTION_EMOJI_PROBE = "fun.sdansku.jingjing.ACTION_EMOJI_PROBE";
    static final String ACTION_AT_PROBE = "fun.sdansku.jingjing.ACTION_AT_PROBE";
    static final String ACTION_EMOJI_READY = "fun.sdansku.jingjing.ACTION_EMOJI_READY";
    static final String ACTION_SEND_EMOJI = "fun.sdansku.jingjing.ACTION_SEND_EMOJI";
    static final String ACTION_SEND_PAT = "fun.sdansku.jingjing.ACTION_SEND_PAT";
    static final String ACTION_EMOJI_TAG_START = "fun.sdansku.jingjing.ACTION_EMOJI_TAG_START";
    static final String ACTION_EMOJI_TAG_PAUSE = "fun.sdansku.jingjing.ACTION_EMOJI_TAG_PAUSE";
    static final String ACTION_EMOJI_TAG_RESUME = "fun.sdansku.jingjing.ACTION_EMOJI_TAG_RESUME";
    static final String ACTION_EMOJI_TAG_CANCEL = "fun.sdansku.jingjing.ACTION_EMOJI_TAG_CANCEL";
    static final String ACTION_EMOJI_TAG_ONE = "fun.sdansku.jingjing.ACTION_EMOJI_TAG_ONE";
    /** 只读自检：跑一遍界面用的同一条 EmojiOps.page，结果写文件，便于无 GUI 核对。 */
    static final String ACTION_EMOJI_SELFTEST = "fun.sdansku.jingjing.ACTION_EMOJI_SELFTEST";

    private static final String TAG = BridgeServer.TAG;

    /** 表情库的磁盘/图片/打标工作都在这个有界队列里，不占主线程。 */
    /** 表情库读写线程池；包级可见，拆出去的动作分发要用。 */
    final java.util.concurrent.ExecutorService emojiExec =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    private final Handler beat = new Handler(Looper.getMainLooper());
    private volatile long lastBeat;
    /** 前台通知管理器。 */
    ServiceNotify notify;
    /** 服务动作分发。 */
    ServiceActions actions;
    /** 状态与广播。 */
    ServiceStatus status_;
    /** 表情打标任务。 */
    EmojiTagging emojiTagging;
    /** 表情同步组件。 */
    ServiceEmoji emoji;

    private EmojiFavorites emojiFavorites;
    private CommandRouter router;
    /** 微信桥；包级可见，拆出去的表情同步需要发只读请求。 */
    BridgeServer bridge;
    /** 当前前台服务实例：供面板“用微信代发”调用（onCreate 赋值，onDestroy 清空）。 */
    static volatile WechatService CURRENT;

    /** 用微信把这句原样发到指定会话（面板群聊窗口的输入框走这里）。 */
    boolean sendSayTo(String talker /* 会话 */, String text /* 正文 */) {
        return bridge != null && bridge.sendSay("ui_" + System.currentTimeMillis(), talker, text);
    }
    private ReplyEngine engine;
    private MessagePipeline pipeline;
    private AgentLink agentLink;
    private ProactiveEngine proactive;
    /** 主动发言要调模型，必须离开主线程；单线程避免同时戳好几个人。 */
    private final java.util.concurrent.ExecutorService proactiveExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private int beatCount;

    private final Runnable beatTask = new Runnable() {
        @Override public void run() {
            if (lastBeat > 0 && SystemClock.elapsedRealtime() - lastBeat > 30_000L) {
                lastBeat = 0;
                markDisconnected("微信连接超时 · 等待重连");
            }
            proactiveTick();
            beat.postDelayed(this, 15_000L);
        }
    };

    /** 心跳 15 秒一次，主动发言每 4 次（约 60 秒）检查一轮。 */
    private void proactiveTick() {
        if (++beatCount < 4) return;
        beatCount = 0;
        final ProactiveEngine target = proactive;
        if (target == null) return;
        try {
            proactiveExec.execute(new Runnable() {
                @Override public void run() {
                    try {
                        target.tick();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private final class RouterHost implements CommandRouter.Host {
        @Override public SharedPreferences prefs() { return WechatService.this.prefs(); }
        @Override public boolean connected() { return prefs().getBoolean("wechat_connected", false); }
        @Override public String appVersion() {
            try {
                String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                return v == null || v.isEmpty() ? "未知" : v;
            } catch (Exception e) {
                return "未知";
            }
        }
        @Override public String modelName() {
            try {
                String m = new ConfigVault(WechatService.this).snapshot().model;
                return m == null || m.trim().isEmpty() ? "未配置" : m.trim();
            } catch (Exception e) {
                return "未配置";
            }
        }
        @Override public String dailyDigest(String talker) {
            try {
                SharedPreferences p = prefs();
                java.util.Set<String> selfNames = InboundSide.collectSelfNamesStatic(p);
                String ambient = AmbientContext.render(talker, p, selfNames);
                if (ambient == null || ambient.trim().isEmpty()) {
                    return "最近没有可总结的群聊记录（需要群里有消息，且群聊上下文开着）。";
                }
                ConfigVault.Snapshot cfg = new ConfigVault(WechatService.this).snapshot();
                if (cfg.endpoint == null || cfg.endpoint.trim().isEmpty()
                        || cfg.model == null || cfg.model.trim().isEmpty()) {
                    return "还没配置主模型，没法生成日报。";
                }
                String prompt = "请把下面的近期群聊记录整理成一份简洁中文日报，分话题要点、重要信息、可跟进事项三部分，每部分用短句；只依据记录内容，不要编造。\n\n" + ambient;
                String out = ModelClient.reply(cfg.endpoint, cfg.apiKey, cfg.model,
                        "你是群聊助理，负责把群聊整理成一份客观、简明的日报。", new org.json.JSONArray(), prompt);
                return (out == null || out.trim().isEmpty()) ? "日报生成失败：模型没返回内容。" : out.trim();
            } catch (Throwable t) {
                Log.w(TAG, "daily_digest_fail " + t.getClass().getSimpleName());
                return "日报生成失败（" + t.getClass().getSimpleName() + "）。";
            }
        }

        @Override public int allowCount() {
            int n = 0;
            for (String e : prefs().getString("wechat_allow", "").trim().split("[\\s,，]+")) {
                if (!e.trim().isEmpty()) n++;
            }
            return n;
        }
        @Override public boolean sendPlain(String id, String text) {
            return bridge.sendReply(id, text);
        }
        @Override public void clearHistory(String scope) {
            ConversationStore store = new ConversationStore(WechatService.this);
            try { store.clear(scope); } finally { store.close(); }
        }
        @Override public String exportMemory() {
            MemoryStore store = new MemoryStore(WechatService.this);
            try {
                File out = new File(getFilesDir(), "memory-" + System.currentTimeMillis() + ".tsv");
                int rows = store.exportTo(out);
                Log.i(TAG, "mem_export rows=" + rows);
                return "已导出 " + rows + " 条\n" + out.getAbsolutePath();
            } catch (Exception e) {
                Log.i(TAG, "mem_export fail " + e.getClass().getSimpleName());
                return "导出失败：" + e.getClass().getSimpleName();
            } finally {
                store.close();
            }
        }
        @Override public int kbCount(String scope) {
            MemoryStore store = new MemoryStore(WechatService.this);
            try { return new KnowledgeStore(store).count(scope); }
            finally { store.close(); }
        }
        @Override public String kbAdd(String question, String answer, String scope) {
            MemoryStore store = new MemoryStore(WechatService.this);
            try {
                long kid = new KnowledgeStore(store).add(question, answer, scope);
                Log.i(TAG, "kb_add id=" + kid);
                return "已添加知识 #" + kid;
            } catch (RuntimeException e) {
                return "添加失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                store.close();
            }
        }
        @Override public String kbSearch(String query, String scope) {
            MemoryStore store = new MemoryStore(WechatService.this);
            try {
                KnowledgeStore kb = new KnowledgeStore(store);
                int total = kb.count(scope);
                java.util.List<KnowledgeStore.Entry> list = (query == null || query.trim().isEmpty())
                        ? kb.list(8, scope) : kb.search(query, 8, scope);
                if (list.isEmpty()) return "知识库共 " + total + " 条，未命中";
                StringBuilder sb = new StringBuilder("知识库共 ").append(total).append(" 条：\n");
                for (KnowledgeStore.Entry e : list) {
                    sb.append('#').append(e.id).append(' ').append(e.question).append(" -> ");
                    String ans = e.answer.replace('\n', ' ');
                    sb.append(ans.length() <= 40 ? ans : ans.substring(0, 40) + "…").append('\n');
                }
                return sb.toString().trim();
            } finally {
                store.close();
            }
        }
        @Override public String kbDelete(long id, String scope) {
            MemoryStore store = new MemoryStore(WechatService.this);
            try {
                int n = new KnowledgeStore(store).delete(id, scope);
                Log.i(TAG, "kb_del id=" + id + " n=" + n);
                return n > 0 ? "已删除 #" + id : "未找到 #" + id;
            } finally {
                store.close();
            }
        }
        @Override public void pushCfg() { pushCurrentCfg(); }
    }

    @Override public void onCreate() {
        super.onCreate();
        CURRENT = this;
        // 通知、动作与状态组件必须先就位：onCreate 一开头就要创建通知渠道。
        notify = new ServiceNotify(this);
        actions = new ServiceActions(this);
        status_ = new ServiceStatus(this);
        notify.ensureChannel();
        // 会话键在 account 缺席时要回退到已登录账号，否则同一会话会裂成 self 与真实账号两条链
        ScopeKey.attach(prefs());
        router = new CommandRouter(new RouterHost());
        bridge = new BridgeServer(this, new BridgeServer.Listener() {
            @Override public void onAuthedHello(String wxver, String state, String nick, String account) {
                lastBeat = SystemClock.elapsedRealtime();
                // 心跳会反复握手；只在「从断到连」的那一次写日志，不然面板上会刷屏
                boolean wasConnected = prefs().getBoolean("wechat_connected", false);
                SharedPreferences.Editor edit = prefs().edit()
                        .putBoolean("wechat_connected", true)
                        .putString("wechat_wxver", wxver == null ? "" : wxver);
                if (nick != null && !nick.trim().isEmpty()) {
                    edit.putString("wechat_detected_nick", nick.trim());
                }
                if (account != null && !account.trim().isEmpty()) {
                    String prev = prefs().getString("wechat_account", "");
                    if (!account.trim().equals(prev)) {
                        // 切号：表情库按账号分区，这里只记录当前账号，不改动旧账号数据
                        Log.i(TAG, "account_switch " + prev + " -> " + account.trim());
                    }
                    edit.putString("wechat_account", account.trim());
                }
                edit.apply();
                status((wxver == null || wxver.isEmpty()) ? state : state + " · 微信版本 " + wxver);
                // 钩子每次（重）连都要重推一次配置：白名单/开关只在 cfg 帧里，漏推会导致
                // 钩子侧 allowed 为空，文件与消息都会被静默拦掉
                pushCurrentCfg();
                Diag.log(TAG, "cfg_repush on_hello");
                if (!wasConnected) {
                    ChatLog.info("微信已连接"
                            + (wxver == null || wxver.isEmpty() ? "" : " · 版本 " + wxver)
                            + (nick == null || nick.trim().isEmpty() ? "" : " · " + nick.trim()));
                }
                pushCurrentCfg();
                notify.refresh();
            }
            @Override public void onChatObserved(String talker) {
                if (!talker.isEmpty() && talker.length() <= 320) {
                    prefs().edit().putString("wechat_last_chat", talker).apply();
                }
            }
            @Override public void onSentAck(String id, boolean queued, String state) {
                status(state);
                engine.recordSentAck(id, queued);
            }
            @Override public void onInboundFrame(JSONObject frame, boolean isImage) {
                // 收到任何帧都算「有互动」：主动发言的空闲计时从这里归零。
                if (proactive != null && frame != null) {
                    String talker = frame.optString("talker", "");
                    if (!talker.isEmpty()) proactive.noteInbound(talker);
                }
                pipeline.handle(frame, isImage);
            }
            /** t=event：hook 侧推送的原始事件（目前只有 message.recall 对方撤回）。
             *  开关 wechat_events_on 关着时 pushEvent 内部直接 return，不会出网。 */
            @Override public void onEventFrame(JSONObject frame) {
                try {
                    String ev = frame == null ? "" : frame.optString("event", "");
                    if (ev.isEmpty()) return;
                    JSONObject data = frame.optJSONObject("data");
                    if (data == null) {
                        data = new JSONObject();
                        String tk = frame.optString("talker", "");
                        if (!tk.isEmpty()) data.put("talker", tk);
                    }
                    Log.i(TAG, "event " + ev + " talker=" + data.optString("talker", "")
                            + " newmsgid=" + data.optString("newmsgid", ""));
                    RemoteTools.pushEvent(prefs(), ev, data);
                } catch (Throwable ignored) {}
            }
            @Override public void onContactsResult(JSONObject frame) {
                handleContactsFrame(frame);
            }
            @Override public void onEmojiList(JSONObject frame) {
                handleEmojiFrame(frame);
            }
            @Override public void onImagePending(String talker) {
                fun.sdansku.jingjing.RecentImageCache.markPending(
                        talker, SystemClock.elapsedRealtime());
                Log.i(TAG, "img_pending talker=" + talker);
            }
            @Override public void onEmojiProbe(JSONObject frame) {
                handleEmojiProbeFrame(frame);
            }
            @Override public void onAtResult(String talker, String user, String text, boolean ok) {
                if (ok) ChatLog.info("发送 -> " + ChatLog.kind(talker) + " (" + ChatLog.shortName(talker) + ") @" + ChatLog.shortName(user) + " " + text);
                else ChatLog.warn("发送失败 ← @" + ChatLog.shortName(user) + " · " + ChatLog.shortName(talker));
            }
            @Override public void onRevokeResult(String id, String talker, boolean ok, String state) {
                if (ok) ChatLog.info("撤回 -> " + ChatLog.kind(talker) + " (" + ChatLog.shortName(talker) + ") " + state);
                else ChatLog.warn("撤回失败 ← " + ChatLog.shortName(talker) + " · " + state);
            }
            @Override public void onDbResult(JSONObject frame) {
                Log.i(TAG, "db_result kind=" + frame.optString("kind", "") + " ok=" + frame.optBoolean("ok", false)
                        + " n=" + (frame.optJSONArray("items") == null ? 0 : frame.optJSONArray("items").length()));
            }
            @Override public void onEmojiBlob(JSONObject frame) {
                handleEmojiBlobFrame(frame);
            }
            @Override public void onDisconnected() {
                lastBeat = 0;
                markDisconnected("微信连接已断开 · 等待重连");
            }
        });
        engine = new ReplyEngine(this, new ReplyEngine.Host() {
            @Override public SharedPreferences prefs() { return WechatService.this.prefs(); }
            @Override public void status(String value) { WechatService.this.status(value); }
            @Override public void markReply(String talker, String sender) { router.markReply(talker, sender); }
            @Override public boolean sendReply(String id, String text) { return bridge.sendReply(id, text); }
            @Override public boolean sendSay(String id, String talker, String text) { return bridge.sendSay(id, talker, text); }
            @Override public boolean sendImage(String id, String talker, String b64, boolean isRaw) { return bridge.sendImage(id, talker, b64, isRaw); }
            @Override public boolean sendFile(String id, String talker, String filename, String b64) { return bridge.sendFile(id, talker, filename, b64); }
            @Override public boolean sendVoice(String id, String talker, String pcmB64, int rate, int ms) { return bridge.sendVoice(id, talker, pcmB64, rate, ms); }
            @Override public boolean sendEmoji(String id, String talker, String md5) { return bridge.sendEmoji(id, talker, md5); }
            @Override public boolean sendPat(String id, String talker, String user) { return bridge.sendPat(id, talker, user); }
            @Override public void onReplyFinished() { notify.refresh(); }
            @Override public boolean bridgeConnected() { return bridge.isAuthedConnected(); }
            @Override public boolean revokeLast(String id, String talker) { return bridge.revokeLast(id, talker); }
            @Override public boolean sendPatSync(String id, String talker, String user) { return bridge.sendPatSync(id, talker, user, 13_000L); }
            @Override public boolean sendAtSync(String id, String talker, String user, String text) { return bridge.sendAtSync(id, talker, user, text, 6_000L); }
            @Override public void onSentResult(String id, String talker, boolean queued, long elapsedMs, String text) {
                if (queued) ChatLog.sent(talker, text, false, elapsedMs);
                else ChatLog.warn("发送失败 ← " + ChatLog.shortName(talker) + " · " + text);
                if (queued && proactive != null) proactive.noteOutbound(talker);
            }
            @Override public org.json.JSONObject dbQuery(String kind, String talker, String keyword, int limit) {
                return bridge.requestDbQuery(kind, talker, keyword, limit, 4_000L);
            }
        });
        InboxStore.init(this);
        emojiFavorites = new EmojiFavorites(this);
        emoji = new ServiceEmoji(this, emojiExec);
        emojiTagging = new EmojiTagging(this, () -> notify.refresh());
        agentLink = new AgentLink(this, new AgentLink.Host() {
            @Override public boolean sendReply(String id, String text) {
                return bridge != null && bridge.sendReply(id, text);
            }

            @Override public boolean sendImage(String id, String talker, String b64, boolean raw) {
                return bridge != null && bridge.sendImage(id, talker, b64, raw);
            }

            @Override public boolean sendSay(String talker, String text) {
                return bridge != null && bridge.sendSay("agent_" + System.currentTimeMillis(), talker, text);
            }

            @Override public void status(String text) {
                WechatService.this.status(text);
            }
        });
        pipeline = new MessagePipeline(prefs(), router, engine, emojiFavorites, agentLink);
        // 启动时就拉一次远程工具清单（后台线程），省得第一轮对话白等一个请求
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    RemoteTools.refreshIfStale(WechatService.this, prefs());
                } catch (Throwable ignored) {
                }
            }
        }, "remote-tools-init").start();
        proactive = new ProactiveEngine(this, new ProactiveEngine.Host() {
            @Override public SharedPreferences prefs() { return WechatService.this.prefs(); }
            @Override public boolean connected() { return bridge != null && bridge.isAuthedConnected(); }
            @Override public boolean sendSay(String id, String talker, String text) {
                return bridge.sendSay(id, talker, text);
            }
            @Override public void status(String value) { WechatService.this.status(value); }
        });

        // Clear stale connection/version on fresh start so an upgraded/disabled
        // WeChat never leaves an old version string sitting in SettingsActivity.
        prefs().edit().putBoolean("wechat_connected", false).putString("wechat_wxver", "").apply();
        bridge.start(); BridgeAutoSync.maybeAutoSync(this); // 首次启动自动下发 token（新装/重装各一次）
        agentLink.start();
        ChatLog.logcatLevel = prefs().getInt("wechat_log_level", 2);
        ChatLog.info("模块服务已启动" + status_.versionSuffix());
        String initial = bridge.hasToken() ? "模块服务已启动 · 等待微信握手" : "模块服务已启动 · 缺少握手 token，桥拒绝连接";
        status(initial);
        notify.promoteForeground(notify.summary());
        beat.postDelayed(beatTask, 15_000L);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        notify.promoteForeground(notify.summary());
        actions.dispatch(intent);
        return START_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "fgs_timeout type=" + fgsType);
        notify.markStopped();
        try { stopForeground(STOP_FOREGROUND_DETACH); } catch (RuntimeException ignored) {}
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onDestroy() {
        if (CURRENT == this) CURRENT = null;
        beat.removeCallbacks(beatTask);
        prefs().edit().putBoolean("wechat_connected", false).putString("wechat_wxver", "").apply();
        bridge.stop();
        if (agentLink != null) agentLink.stop();
        if (pipeline != null) pipeline.shutdown();
        emojiExec.shutdownNow();
        proactiveExec.shutdownNow();
        if (emojiFavorites != null) emojiFavorites.shutdown();
        if (emojiTagging != null) emojiTagging.stop();
        engine.shutdown();
        super.onDestroy();
    }

    /** 配置读取，同时满足点按发送能力的接口要求。 */
    @Override public SharedPreferences prefs() {
        return getSharedPreferences("agent_config", MODE_PRIVATE);
    }

    /** 今日回复数，供通知摘要使用。 */
    int repliesToday() { return router == null ? 0 : router.repliesToday(); }

    /** 桥是否已握手在线，供点按发送判定。 */
    @Override public boolean connected() { return bridge != null && bridge.isAuthedConnected(); }
    /** 点按拍一拍。 */
    @Override public boolean sendPat(String id /* 消息键 */, String talker /* 会话 */, String user /* 被拍者 */) {
        return bridge != null && bridge.sendPat(id, talker, user);
    }
    /** 点按发表情。 */
    @Override public boolean sendEmoji(String id /* 消息键 */, String talker /* 会话 */, String md5 /* 素材标识 */) {
        return bridge != null && bridge.sendEmoji(id, talker, md5);
    }
    /** 点按发图。 */
    @Override public boolean sendImage(String id /* 消息键 */, String talker /* 会话 */, String b64 /* 图片载荷 */, boolean raw /* 原图标志 */) {
        return bridge != null && bridge.sendImage(id, talker, b64, raw);
    }
    /** 面板状态文案，同时满足点按发送能力的接口要求。 */
    @Override public void status(String value) {
        prefs().edit().putString("wechat_state", value).apply();
    }

    /** 当前登录账号；表情库与素材按它隔离。 */
    @Override public String account() {
        return EmojiLibrary.normalizeAccount(prefs().getString("wechat_account", ""));
    }

    /** 表情库探针回包。 */
    private void handleEmojiProbeFrame(JSONObject frame /* 探针回包 */) { emoji.handleProbe(frame); }

    /** 表情原图字节回包。 */
    private void handleEmojiBlobFrame(JSONObject frame /* 原图回包 */) { emoji.handleBlob(frame); }

    /** 收藏表情清单回包。 */
    private void handleEmojiFrame(JSONObject frame /* 清单回包 */) { emoji.handleList(frame); }

    /** 断线标记。 */
    private void markDisconnected(String note /* 状态说明 */) { status_.markDisconnected(note); }

    /** 联系人回包。 */
    private void handleContactsFrame(JSONObject frame /* 联系人回包 */) { status_.handleContacts(frame); }

    /** 联系人广播。 */
    void notifyContactsReady(boolean ok /* 是否成功 */, int count /* 条数 */, String err /* 失败原因 */) {
        status_.notifyContactsReady(ok, count, err);
    }

    /** 把当前配置推给微信侧。 */
    void pushCurrentCfg() {
        Diag.bind(prefs());
        status_.pushCurrentCfg();
    }

}
