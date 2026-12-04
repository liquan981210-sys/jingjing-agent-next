package fun.sdansku.jingjing;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Offline asset UI. Model credentials and model traffic stay in native code. */
public final class MainActivity extends Activity {
    private static final String PAGE = "https://appassets.androidplatform.net/ui/index.html";
    static final int PICK_FILE = 71;
    static final int REQ_EXPORT_BACKUP = 101;
    static final int REQ_IMPORT_MERGE = 102;
    static final int REQ_IMPORT_REPLACE = 103;
    static final int REQ_PICK_MEDIA = 104;
    /** 表情库手动导入（SAF 多选）。 */
    static final int REQ_IMPORT_EMOJI = 105;
    static final int REQ_IMPORT_KB_DOCUMENT = 106;
    static final int MAX_MESSAGE = 3300;
    static final int MAX_INPUT = 16000;
    static final String FAILED = "操作失败，请稍后重试。";
    static final String BUSY = "任务较多，请稍后重试。";
    final Object gate = new Object();
    final Map<String, ReplyTask> replies = new HashMap<>();
    WebAssets assets;
    /** 文件与表情导入。 */
    FileImport files;
    /** 状态推送。 */
    StatusPusher status;
    final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(4),
            new ThreadPoolExecutor.AbortPolicy()) {
        @Override protected void terminated() {
            // shutdown() drains every accepted operation before closing its database.
            try {
                if (store != null) store.close();
            } finally {
                super.terminated();
            }
        }
    };
    final ExecutorService uiOps = Executors.newSingleThreadExecutor();
    /** 表情库读写单独一条队列，避免和界面数据发布互相阻塞。 */
    final ExecutorService emojiOps = Executors.newSingleThreadExecutor();
    private BroadcastReceiver contactsRx;
    private BroadcastReceiver emojiRx;
    ConversationStore store;
    ConfigVault vault;
    WebView web;
    volatile boolean destroyed;
    boolean pageReady;
    boolean picking;
    long lastPushedInboxId = 0L;
    private SharedPreferences.OnSharedPreferenceChangeListener preferenceListener;
    private boolean backPending;
    private String pendingShare;
    volatile String pickedText;
    volatile String pendingMediaTag = "";
    /** 表情手动导入：请求 id 与用户填的名称，跨 onActivityResult 传递。 */
    volatile String pendingEmojiId = "";
    volatile String pendingEmojiName = "";

    // Kept for the existing LSPosed module activation hook.
    public static boolean moduleActive() { return false; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new ConversationStore(getApplicationContext());
        vault = new ConfigVault(getApplicationContext());
        preferenceListener=(preferences,key)->{
            if(key==null) return;
            // wechat_state 每 15s 被 beatTask 刷一次，但只有状态文本本身变了才需要推，别白刷 150 条全量数据
            if(key.equals("wechat_state")){
                runOnUiThread(()->status.publishControlData());
                return;
            }
            if(key.startsWith("wechat_")||key.equals("api_key_ciphertext")||key.equals("model")||key.equals("backup_model")||key.equals("persona")){
                runOnUiThread(()->{ status.publishStatus(); status.publishControlData(); });
            }
        };
        contactsRx = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (destroyed) return;
                boolean ok = intent.getBooleanExtra("ok", false);
                int count = intent.getIntExtra("count", 0);
                String err = intent.getStringExtra("err");
                status.publishControlData();
                if (ok) toast("已同步最新群聊与好友（" + count + " 条）", false);
                else toast("同步失败：" + (err == null || err.isEmpty() ? "请先打开微信" : err), true);
            }
        };
        emojiRx = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (destroyed) return;
                status.publishControlData();
                boolean ok = intent.getBooleanExtra("ok", false);
                if (ok) toast("表情列表已同步（" + intent.getIntExtra("count", 0) + " 个）", false);
                else toast("表情同步失败：" + intent.getStringExtra("err"), true);
            }
        };
        IntentFilter eFilter = new IntentFilter(WechatService.ACTION_EMOJI_READY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(emojiRx, eFilter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(emojiRx, eFilter);
        IntentFilter cFilter = new IntentFilter(WechatService.ACTION_CONTACTS_READY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(contactsRx, cFilter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(contactsRx, cFilter);
        getSharedPreferences("agent_config",MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferenceListener);
        try { startService(new Intent(this, WechatService.class)); }
        catch (RuntimeException ignored) { }

        assets = new WebAssets(this);
        files = new FileImport(this);
        status = new StatusPusher(this);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(0xFFF6F6F6);
        getWindow().setNavigationBarColor(0xFFF6F6F6);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        FrameLayout frame = new FrameLayout(this);
        web = new WebView(this);
        web.setBackgroundColor(0xFFF6F6F6);
        frame.addView(web, new FrameLayout.LayoutParams(-1, -1));
        // The native container owns all safe-area/keyboard space; inject no CSS offsets.
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets occupied = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.ime());
            view.setPadding(occupied.left, occupied.top, occupied.right, occupied.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(frame);
        frame.requestApplyInsets();

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBlockNetworkLoads(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setGeolocationEnabled(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setDownloadListener((url, agent, disposition, mime, length) -> { });
        web.addJavascriptInterface(new WebBridge(this), "Native");
        web.setWebChromeClient(new android.webkit.WebChromeClient(){
            @Override public boolean onJsConfirm(WebView view,String url,String message,android.webkit.JsResult result){
                if(!assets.sameOrigin(Uri.parse(url))||destroyed){result.cancel();return true;}
                new android.app.AlertDialog.Builder(MainActivity.this).setMessage(message)
                    .setPositiveButton("确认",(d,w)->result.confirm()).setNegativeButton("取消",(d,w)->result.cancel())
                    .setOnCancelListener(d->result.cancel()).show();return true;
            }
            @Override public boolean onJsAlert(WebView view,String url,String message,android.webkit.JsResult result){
                if(!assets.sameOrigin(Uri.parse(url))||destroyed){result.cancel();return true;}
                new android.app.AlertDialog.Builder(MainActivity.this).setMessage(message)
                    .setPositiveButton("知道了",(d,w)->result.confirm()).setOnCancelListener(d->result.cancel()).show();return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,
                    WebResourceRequest request) {
                return assets.asset(request.getUrl(), request.getMethod());
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                return assets.asset(Uri.parse(url), "GET");
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view,
                    WebResourceRequest request) {
                return !assets.sameOrigin(request.getUrl());
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !assets.sameOrigin(Uri.parse(url));
            }
            @Override public void onPageStarted(WebView view, String url,
                    android.graphics.Bitmap favicon) {
                pageReady = false;
                if (!assets.sameOrigin(Uri.parse(url))) view.stopLoading();
            }
            @Override public void onPageFinished(WebView view, String url) {
                Uri uri = Uri.parse(url);
                if (destroyed || !assets.sameOrigin(uri) || !"/ui/index.html".equals(uri.getPath())) return;
                pageReady = true;
                status.publishStatus();
                deliverShare();
                view.postDelayed(() -> status.publishStatus(), 250);
            }
        });
        if (state == null) acceptShare(getIntent());
        else pendingShare = state.getString("pendingShare");
        web.loadUrl(PAGE);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (destroyed) return;
        if (requestCode == REQ_IMPORT_EMOJI) {
            final String reqId = pendingEmojiId;
            final String name = pendingEmojiName;
            pendingEmojiId = "";
            pendingEmojiName = "";
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                files.emojiImportResult(reqId, false, "已取消选图");
                return;
            }
            files.importEmojiFromUri(data.getData(), reqId, name);
            return;
        }
        if (requestCode == REQ_IMPORT_KB_DOCUMENT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                toast("已取消文件导入", false);
                return;
            }
            final Uri documentUri = data.getData();
            chooseKbImportScope(documentUri);
            return;
        }
        if (requestCode == REQ_PICK_MEDIA) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            final Uri imgUri = data.getData();
            final String tag = pendingMediaTag;
            uiOps.execute(() -> {
                try {
                    MediaLibrary.Item added = MediaLibrary.addFromUri(MainActivity.this, imgUri, tag);
                    runOnUiThread(() -> status.publishControlData());
                    toast("已添加素材「" + added.tag + "」（" + (added.bytes / 1024) + "KB）", false);
                } catch (Exception e) {
                    toast("添加失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), true);
                }
            });
            return;
        }
        if (requestCode == REQ_EXPORT_BACKUP || requestCode == REQ_IMPORT_MERGE || requestCode == REQ_IMPORT_REPLACE) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            final Uri targetUri = data.getData();
            if (requestCode == REQ_EXPORT_BACKUP) {
                uiOps.execute(() -> {
                    MemoryStore ms = new MemoryStore(MainActivity.this);
                    try {
                        JSONObject root = ms.exportBackupJson();
                        int mN = root.getJSONArray("memos").length();
                        int kN = root.getJSONArray("kb").length();
                        OutputStream out = getContentResolver().openOutputStream(targetUri);
                        if (out == null) throw new IOException("无法写入");
                        try { out.write(root.toString(2).getBytes("UTF-8")); out.flush(); }
                        finally { try { out.close(); } catch (Exception ignored) {} }
                        toast("已导出备份：" + mN + " 条记忆 + " + kN + " 条知识", false);
                    } catch (Exception e) {
                        toast("导出失败：" + e.getClass().getSimpleName(), true);
                    } finally { ms.close(); }
                });
            } else {
                final boolean replace = (requestCode == REQ_IMPORT_REPLACE);
                uiOps.execute(() -> {
                    MemoryStore ms = new MemoryStore(MainActivity.this);
                    try {
                        String json = files.readUtf8Uri(targetUri, 4 * 1024 * 1024);
                        int[] counts = ms.importBackupJson(json, replace);
                        runOnUiThread(() -> { status.publishStatus(); status.publishControlData(); });
                        toast((replace ? "已覆盖恢复：" : "已合并恢复：新增 ")
                                + counts[0] + " 条记忆 + " + counts[1] + " 条知识", false);
                    } catch (Exception e) {
                        toast("导入失败，请确认是有效的鲸鲸备份 JSON", true);
                    } finally { ms.close(); }
                });
            }
            return;
        }
        if (requestCode != PICK_FILE) return;
        picking = false;
        if (destroyed) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            attachment("", "已取消选择。");
            return;
        }
        final Uri uri = data.getData();
        synchronized (gate) {
            if (destroyed) return;
            try {
                worker.execute(() -> {
                    try {
                        String text = TextFiles.read(getApplicationContext(), uri);
                        pickedText = text;
                        attachment(text, null);
                    } catch (Exception ignored) {
                        attachment("", "无法读取文件，请选择 UTF-8 文本文件。");
                    }
                });
            } catch (RejectedExecutionException ignored) { attachment("", BUSY); }
        }
    }

    // ------------------------------------------------------ 表情手动导入（SAF）

    /** 导入知识前先选房间：聊天召回按房间隔离，导入必须落到某个会话或全局桶。 */
    private void chooseKbImportScope(final Uri uri) {
        SharedPreferences p = getSharedPreferences("agent_config", MODE_PRIVATE);
        final String account = p.getString("wechat_account", "");
        String raw = p.getString("wechat_allow", "");
        final java.util.List<String> talkers = new java.util.ArrayList<>();
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            int bar = t.indexOf('|');
            String tk = bar >= 0 ? t.substring(bar + 1) : t;
            if (!tk.isEmpty() && !talkers.contains(tk)) talkers.add(tk);
        }
        java.util.List<String> items = new java.util.ArrayList<>();
        items.add("全局共享桶（不进入任何房间召回）");
        for (String tk : talkers) items.add("会话：" + tk);
        new android.app.AlertDialog.Builder(this)
                .setTitle("导入到哪个房间？")
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String scope = "";
                    if (which > 0) {
                        String tk = talkers.get(which - 1);
                        scope = ScopeKey.check(ScopeKey.of(account, tk), tk);
                    }
                    final String chosen = scope;
                    uiOps.execute(() -> files.importKnowledgeDocument(uri, chosen));
                })
                .show();
    }

    void result(String id, String text, String error) {
        try {
            emit("__nativeResult", new JSONObject().put("id", id).put("text", text)
                    .put("error", error == null ? JSONObject.NULL : error));
        } catch (JSONException ignored) { }
    }

    void attachment(String text, String error) {
        try {
            emit("__nativeAttachment", new JSONObject().put("text", text)
                    .put("error", error == null ? JSONObject.NULL : error));
        } catch (JSONException ignored) { }
    }

    void emit(String callback, JSONObject payload) {
        final String json = payload.toString().replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
        runOnUiThread(() -> {
            if (destroyed || !pageReady || web == null) return;
            web.evaluateJavascript("if(typeof window." + callback + "==='function'){window."
                    + callback + "(" + json + ");}", null);
        });
    }

    @Override protected void onResume() {
        super.onResume();
        status.publishStatus();
        status.publishControlData();
    }

    void toast(String msg, boolean err) {
        try {
            emit("__nativeToast", new JSONObject().put("text", msg).put("error", err));
        } catch (JSONException ignored) {}
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptShare(intent);
        deliverShare();
    }

    void acceptShare(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        try {
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null) {
                int end = Math.min(text.length(), MAX_MESSAGE);
                if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))
                        && Character.isLowSurrogate(text.charAt(end))) end--;
                pendingShare = text.subSequence(0, end).toString();
            }
        } catch (RuntimeException ignored) { }
    }

    void deliverShare() {
        if (!pageReady || pendingShare == null || destroyed) return;
        try {
            emit("__nativeShare", new JSONObject().put("text", pendingShare));
            pendingShare = null;
        } catch (JSONException ignored) { }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (pendingShare != null) state.putString("pendingShare", pendingShare);
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        if (destroyed || backPending) return;
        if (!pageReady || web == null) { finish(); return; }
        backPending = true;
        web.evaluateJavascript("(function(){try{return typeof window.__nativeBack==='function'"
                + "&&window.__nativeBack()===true;}catch(e){return false;}})()", value -> {
                    backPending = false;
                    if (!destroyed && !"true".equals(value)) finish();
                });
    }

    @Override protected void onDestroy() {
        if(preferenceListener!=null)getSharedPreferences("agent_config",MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(preferenceListener);
        synchronized (gate) {
            destroyed = true;
            for (ReplyTask task : replies.values()) task.canceled = true;
            replies.clear();
            worker.shutdown(); // No HTTP interruption; terminated() closes the store.
        }
        if (contactsRx != null) {
            try { unregisterReceiver(contactsRx); } catch (IllegalArgumentException ignored) {}
            contactsRx = null;
        }
        if (emojiRx != null) {
            try { unregisterReceiver(emojiRx); } catch (IllegalArgumentException ignored) {}
            emojiRx = null;
        }
        uiOps.shutdownNow();
        emojiOps.shutdownNow();
        pageReady = false;
        if (web != null) {
            web.stopLoading();
            web.removeJavascriptInterface("Native");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
    /** 供桥包装一个回复任务；内部类不能从外部直接 new。 */
    ReplyTask newReplyTask(String id /* 请求键 */, String session /* 会话键 */, String text /* 用户输入 */) {
        return new ReplyTask(id, session, text);
    }

    final class ReplyTask implements Runnable {
        final String id, session, text;
        boolean canceled; // Always accessed under gate, including UI delivery.
        ReplyTask(String id, String session, String text) {
            this.id = id;
            this.session = session;
            this.text = text;
        }
        @Override public void run() {
            String answer = "";
            String error = null;
            try {
                synchronized (gate) {
                    if (destroyed || canceled) { replies.remove(id); return; }
                }
                ConfigVault.Snapshot config = vault.snapshot();
                answer = ModelClient.reply(config.endpoint, config.apiKey, config.model,
                        config.persona, store.history(WebBridge.sessionKey(session)), text);
                synchronized (gate) {
                    if (!destroyed && !canceled) store.addTurn(WebBridge.sessionKey(session), text, answer);
                }
            } catch (Exception failure) {
                String detail=failure.getMessage();
                if(detail!=null&&detail.matches("Model request failed \\(HTTP [0-9]{3}\\)\\.")){
                    error="模型接口返回 HTTP "+detail.replaceAll("[^0-9]","")+"，请检查设置。";
                }else if("Could not reach model endpoint.".equals(detail)){
                    error="无法连接模型接口，请检查网络与 HTTPS 地址。";
                }else if(detail!=null&&detail.contains("Invalid HTTPS model endpoint")){
                    error="请在设置中填写完整的 HTTPS chat/completions 地址。";
                }else if(detail!=null&&detail.contains("API key")){
                    error="请在设置中填写并保存模型密钥。";
                }else if(detail!=null&&(detail.contains("tool")||detail.contains("Tool"))){
                    error="模型未完成工具调用，请确认所选模型支持 function calling。";
                }else{error="请求未完成，请检查模型配置后重试。";}
            }
            final String output = answer;
            final String failure = error;
            runOnUiThread(() -> {
                synchronized (gate) {
                    if (replies.get(id) != this) return;
                    replies.remove(id);
                    if (!destroyed && !canceled) result(id, failure == null ? output : "", failure);
                }
            });
        }
    }

}
