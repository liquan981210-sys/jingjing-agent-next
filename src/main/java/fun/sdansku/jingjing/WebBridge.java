package fun.sdansku.jingjing;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;

/**
 * WebView 的 JS 桥：界面上每个按钮最终都落到这里的方法上。
 *
 * 原是 {@code MainActivity} 的内部类，因持有外部实例而耦合了三十多个宿主成员，
 * 与活动的生命周期、状态推送混杂。拆成独立类后宿主状态改为显式持有，
 * 三个入参校验（会话、请求键、会话键派生）一并带走；JS 侧绑定名仍是 {@code Native}，前端无需改动。
 */
public final class WebBridge {
    /** 宿主活动：WebView、状态推送、结果回传都在那边。 */
    private final MainActivity activity;

    /** 绑定宿主活动。 */
    WebBridge(MainActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

        /**
         * 表情库统一入口。前端一次一个 op，回包走 __nativeEmoji。
         * 所有磁盘/DB 操作都在 emojiOps 后台线程，主线程只做 emit。
         */
        @JavascriptInterface public void emojiOp(String payload) {
            if (payload == null || payload.length() > 20000) return;
            // import 需要 Activity 起 SAF 选择器，不能丢给后台线程，这里先截住。
            String earlyId = "", earlyOp = "", earlyName = "";
            try {
                JSONObject head = new JSONObject(payload);
                earlyId = head.optString("id", "");
                earlyOp = head.optString("op", "");
                earlyName = head.optString("name", "");
            } catch (Exception ignored) { }
            if ("import".equals(earlyOp)) {
                activity.files.launchEmojiImport(earlyId, earlyName);
                return;
            }
            activity.emojiOps.execute(() -> {
                JSONObject resp = new JSONObject();
                String id = "";
                String op = "";
                try {
                    JSONObject req = new JSONObject(payload);
                    id = req.optString("id", "");
                    op = req.optString("op", "");
                    resp.put("id", id).put("op", op);
                    JSONObject data = EmojiOps.handle(activity, req);
                    if (data == null) {
                        resp.put("ok", false).put("error", "unknown_op");
                    } else if (data.has("_error")) {
                        resp.put("ok", false).put("error", data.optString("_error"));
                    } else {
                        resp.put("ok", true).put("data", data);
                    }
                } catch (Exception e) {
                    try {
                        resp.put("ok", false).put("error", "bad_request");
                    } catch (Exception ignored) {}
                }
                activity.emit("__nativeEmoji", resp);
            });
        }

        @JavascriptInterface public void request(String id, String session, String text) {
            if (!validId(id)) return;
            String attachment = activity.pickedText;
            boolean includesAttachment = attachment != null && !attachment.isEmpty()
                    && text != null && text.contains(attachment);
            if (!validSession(session) || text == null || text.trim().isEmpty()
                    || text.length() > MainActivity.MAX_INPUT
                    || (text.length() > MainActivity.MAX_MESSAGE && !includesAttachment)) {
                activity.result(id, "", MainActivity.FAILED);
                return;
            }
            // Longer input must contain text actually read through the native picker;
            // the shared bridge still caps the combined question and file at 16000.
            synchronized (activity.gate) {
                if (activity.destroyed) return;
                if (activity.replies.containsKey(id)) return;
                MainActivity.ReplyTask task = activity.newReplyTask(id, session, text);
                activity.replies.put(id, task);
                try { activity.worker.execute(task); }
                catch (RejectedExecutionException ignored) {
                    activity.replies.remove(id);
                    activity.result(id, "", MainActivity.BUSY);
                }
            }
        }

        /** 面板群聊窗口：把输入框的内容用微信原样发到指定会话（不走模型）。 */
        @JavascriptInterface public void sendWechat(String id, String talker, String text) {
            if (!validId(id)) return;
            String tk = talker == null ? "" : talker.trim();
            if (tk.isEmpty() || tk.length() > 200
                    || (!tk.startsWith("wxid_") && !tk.endsWith("@chatroom"))) {
                activity.result(id, "", "会话无效");
                return;
            }
            String body = text == null ? "" : text.trim();
            if (body.isEmpty() || body.length() > MainActivity.MAX_MESSAGE) {
                activity.result(id, "", "消息为空或过长");
                return;
            }
            WechatService svc = WechatService.CURRENT;
            if (svc == null) {
                activity.result(id, "", "微信服务未启动");
                return;
            }
            boolean ok = svc.sendSayTo(tk, body);
            activity.result(id, ok ? "ok" : "", ok ? "" : "微信桥未连接，未发送");
        }

        @JavascriptInterface public void cancel(String id) {
            synchronized (activity.gate) {
                MainActivity.ReplyTask task = activity.replies.get(id);
                if (task != null) task.canceled = true;
            }
        }

        @JavascriptInterface public void ready() {
            android.util.Log.i("JingjingUI", "native ready() called");
            InboxStore.init(activity);
            activity.runOnUiThread(() -> { activity.pageReady = true; activity.status.publishStatus(); activity.status.publishControlData(); activity.deliverShare(); });
        }
        @JavascriptInterface public void getControlData() {
            InboxStore.init(activity);
            activity.runOnUiThread(() -> { if (!activity.destroyed) activity.status.publishControlData(); });
        }
        @JavascriptInterface public void saveWechatConfig(String rawJson) {
            if (rawJson == null || rawJson.length() > 32_000) return;
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                try {
                    JSONObject o = new JSONObject(rawJson);
                    SharedPreferences p = activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
                    SharedPreferences.Editor ed = p.edit();
                    ConfigWriter.apply(ed, o);
                    ed.apply();
                    try { activity.startService(new Intent(activity, WechatService.class).setAction(WechatService.ACTION_PUSH_CFG)); }
                    catch (RuntimeException ignored) {}
                    activity.runOnUiThread(() -> { activity.status.publishStatus(); activity.status.publishControlData(); });
                    activity.toast("微信配置已保存并推送", false);
                } catch (Exception e) {
                    activity.toast("保存失败：配置格式无效", true);
                }
            });
        }
        @JavascriptInterface public void saveChatRule(String talker, String mode, String chatPersona) {
            if (talker == null || talker.trim().isEmpty() || talker.length() > 200) return;
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                ChatRuleStore.put(activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE), talker, mode, chatPersona);
                activity.runOnUiThread(() -> activity.status.publishControlData());
                activity.toast("已保存会话规则", false);
            });
        }
        @JavascriptInterface public void saveSkills(String json) {
            if (json == null || json.length() > 200000) return;
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                boolean ok = false;
                try {
                    ok = SkillStore.saveAll(activity, new org.json.JSONArray(json));
                } catch (Exception ignored) {}
                final boolean saved = ok;
                activity.runOnUiThread(() -> {
                    activity.status.publishControlData();
                    activity.toast(saved ? "技能已保存" : "技能保存失败（检查 id、数量）", !saved);
                });
            });
        }

        @JavascriptInterface public void setToolEnabled(String name, boolean enabled) {
            if (!ToolRegistry.has(name)) return;
            activity.uiOps.execute(() -> {
                activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).edit()
                        .putBoolean(ToolRegistry.PREF_PREFIX + name, enabled).apply();
                activity.runOnUiThread(() -> activity.status.publishControlData());
            });
        }

        @JavascriptInterface public void linuxOp(String op) {
            if (activity.destroyed || op == null) return;
            activity.uiOps.execute(() -> {
                String out = LinuxCommand.run(activity, op, this::emitLinux);
                if (out == null) return;
                emitLinux(out);
                activity.runOnUiThread(() -> activity.status.publishControlData());
            });
        }

        private void emitLinux(String msg) {
            try {
                activity.emit("__nativeLinux", new JSONObject().put("msg", msg == null ? "" : msg));
            } catch (JSONException ignored) {}
        }

        @JavascriptInterface public void setSkillShell(boolean enabled, String rootfs) {
            if (activity.destroyed) return;
            activity.uiOps.execute(() -> {
                SkillStore.setShellAllowed(activity, enabled);
                SkillRunner.setRootfs(activity, rootfs);
                activity.runOnUiThread(() -> {
                    activity.status.publishControlData();
                    activity.toast(enabled ? "已允许执行命令" : "已关闭命令执行", false);
                });
            });
        }

        @JavascriptInterface public void sendEmoji(String md5, String talker) {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                try {
                    activity.startService(new Intent(activity, WechatService.class)
                            .setAction(WechatService.ACTION_SEND_EMOJI)
                            .putExtra("md5", md5).putExtra("talker", talker));
                    activity.toast("已请求发送表情", false);
                } catch (RuntimeException e) { activity.toast("无法连接本地服务", true); }
            });
        }
        @JavascriptInterface public void fetchContacts() {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                try {
                    activity.startService(new Intent(activity, WechatService.class).setAction(WechatService.ACTION_FETCH_CONTACTS));
                } catch (RuntimeException e) {
                    activity.toast("无法连接本地服务", true);
                }
            });
        }
        @JavascriptInterface public void kbAdd(String question, String answer) {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                MemoryStore ms = new MemoryStore(activity);
                try {
                    long kid = new KnowledgeStore(ms).add(question, answer, "");
                    activity.runOnUiThread(() -> { activity.status.publishStatus(); activity.status.publishControlData(); });
                    activity.toast("已添加知识 #" + kid, false);
                } catch (RuntimeException e) {
                    activity.toast(e.getMessage() == null ? "添加失败" : e.getMessage(), true);
                } finally { ms.close(); }
            });
        }
        @JavascriptInterface public void kbDelete(long id) {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                MemoryStore ms = new MemoryStore(activity);
                try {
                    new KnowledgeStore(ms).delete(id, "");
                    activity.runOnUiThread(() -> { activity.status.publishStatus(); activity.status.publishControlData(); });
                    activity.toast("已删除知识 #" + id, false);
                } finally { ms.close(); }
            });
        }
        @JavascriptInterface public void pickKnowledgeDocument() {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                        .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                        })
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try { activity.startActivityForResult(i, MainActivity.REQ_IMPORT_KB_DOCUMENT); }
                catch (RuntimeException e) { activity.toast("系统文件选择器不可用", true); }
            });
        }
        @JavascriptInterface public void syncToken() {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                BridgeSync.Result r = BridgeSync.syncToWechat(activity); // 统一走 BridgeSync，与原生设置页同一套实现
                if (r.ok) {
                    try {
                        activity.startService(new Intent(activity, WechatService.class)
                                .setAction(WechatService.ACTION_RELOAD_TOKEN));
                    } catch (RuntimeException ignored) {}
                    activity.runOnUiThread(() -> activity.status.publishControlData());
                }
                activity.toast(r.message, !r.ok);
            });
        }
        @JavascriptInterface public void exportBackup() {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date());
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, "jingjing-backup-" + stamp + ".json");
                try { activity.startActivityForResult(i, MainActivity.REQ_EXPORT_BACKUP); }
                catch (RuntimeException e) { activity.toast("系统文件选择器不可用", true); }
            });
        }
        @JavascriptInterface public void pickMediaImage(String tag) {
            activity.pendingMediaTag = tag == null ? "" : tag.trim();
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                try { activity.startActivityForResult(i, MainActivity.REQ_PICK_MEDIA); }
                catch (RuntimeException e) { activity.toast("系统图片选择器不可用", true); }
            });
        }
        @JavascriptInterface public void deleteMediaImage(String id) {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                boolean ok = MediaLibrary.delete(activity, id);
                activity.runOnUiThread(() -> activity.status.publishControlData());
                if (ok) activity.toast("已删除图片素材", false);
            });
        }
        @JavascriptInterface public void testSendMediaImage(String mediaId, String talker) {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                try {
                    activity.startService(new Intent(activity, WechatService.class)
                            .setAction(WechatService.ACTION_SEND_MEDIA)
                            .putExtra("media_id", mediaId)
                            .putExtra("talker", talker));
                    activity.toast("已请求发送图片到微信", false);
                } catch (RuntimeException e) {
                    activity.toast("无法连接本地服务", true);
                }
            });
        }
        @JavascriptInterface public void importBackup(boolean replace) {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try { activity.startActivityForResult(i, replace ? MainActivity.REQ_IMPORT_REPLACE : MainActivity.REQ_IMPORT_MERGE); }
                catch (RuntimeException e) { activity.toast("系统文件选择器不可用", true); }
            });
        }
        @JavascriptInterface public void openSettings() {
            activity.runOnUiThread(() -> {
                if (activity.destroyed) return;
                try {
                    activity.startActivity(new Intent().setClassName(activity,
                            "fun.sdansku.jingjing.SettingsActivity"));
                } catch (RuntimeException ignored) { activity.result("", "", MainActivity.FAILED); }
            });
        }

        @JavascriptInterface public void pickFile() {
            activity.runOnUiThread(() -> {
                if (activity.destroyed || activity.picking) return;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    activity.picking = true;
                    activity.startActivityForResult(intent, MainActivity.PICK_FILE);
                } catch (RuntimeException ignored) {
                    activity.picking = false;
                    activity.attachment("", MainActivity.FAILED);
                }
            });
        }

        @JavascriptInterface public void clearLogs(boolean resetStats) {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                InboxStore.init(activity);
                if (resetStats) InboxStore.clearAll();
                else InboxStore.clear();
                activity.lastPushedInboxId = 0L;
                activity.runOnUiThread(() -> activity.status.publishControlData());
                activity.toast(resetStats ? "已清空日志与统计" : "已清空日志列表", false);
            });
        }
        @JavascriptInterface public void logsPull(long after, boolean info, boolean warn, boolean error) {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                try {
                    JSONObject res = new JSONObject()
                            .put("last", ChatLog.lastSeq())
                            .put("items", ChatLog.snapshot(after, info, warn, error));
                    activity.emit("__nativeLogs", res);
                } catch (JSONException ignored) {}
            });
        }
        @JavascriptInterface public void exportLogsTxt() {
            activity.uiOps.execute(() -> {
                if (activity.destroyed) return;
                try {
                    String txt = ChatLog.dump();
                    File dir = new File(activity.getFilesDir(), "exports");
                    dir.mkdirs();
                    String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
                    File out = new File(dir, "jingjing-logs-" + stamp + ".txt");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(txt.getBytes("UTF-8"));
                    }
                    // 顺手发系统分享或写入 Download 目录方便取用
                    File dl = new File("/sdcard/Download/jingjing-logs-" + stamp + ".txt");
                    try (FileOutputStream fos = new FileOutputStream(dl)) {
                        fos.write(txt.getBytes("UTF-8"));
                        activity.toast("已导出到 Download/jingjing-logs-" + stamp + ".txt", false);
                    } catch (Throwable ignored) {
                        activity.toast("已导出到 " + out.getAbsolutePath(), false);
                    }
                } catch (Throwable t) {
                    activity.toast("导出失败：" + t.getClass().getSimpleName(), true);
                }
            });
        }
        @JavascriptInterface public void clearStreamLogs() {
            ChatLog.clear();
            logsPull(0L, true, true, true);
            activity.toast("已清空实时流水", false);
        }
        @JavascriptInterface public void clearSession(String id, String session) {
            if (!validId(id) || !validSession(session)) { activity.result(id == null ? "" : id, "", MainActivity.FAILED); return; }
            synchronized (activity.gate) {
                if (activity.destroyed) return;
                try {
                    // Queue with requests under the same gate: prior turns are
                    // cleared before later requests can read this session's history.
                    activity.worker.execute(() -> {
                        try { activity.store.clear(sessionKey(session)); activity.result(id,"",null); }
                        catch (RuntimeException ignored) { activity.result(id, "", MainActivity.FAILED); }
                    });
                    for (MainActivity.ReplyTask task : activity.replies.values()) {
                        if (session.equals(task.session)) task.canceled = true;
                    }
                } catch (RejectedExecutionException ignored) { activity.result(id, "", MainActivity.BUSY); }
            }
        }

    static boolean validSession(String value) {
        return value != null && value.length() >= 1 && value.length() <= 120;
    }

    static boolean validId(String value) {
        return value != null && value.length() >= 1 && value.length() <= 120;
    }

    static String sessionKey(String session) {
        if (session == null) return null;
        // 绑定真实微信会话（面板试聊）：直接落到该房间的会话键，与微信侧共用记忆
        if (session.startsWith("wechat:")) {
            String normalized = ScopeKey.normalize(session);
            return normalized == null ? "ui:unknown" : normalized;
        }
        if (session.startsWith("wxid_") || session.endsWith("@chatroom")) {
            return ScopeKey.check(ScopeKey.of(ScopeKey.accountForScope(), session), session);
        }
        // Store trims keys and rejects NUL. Escape only the reserved marker, NUL and
        // terminal trim characters so arbitrary JS session strings remain distinct.
        StringBuilder key = new StringBuilder("ui:");
        int end = session.length();
        while (end > 0 && session.charAt(end - 1) <= ' ') end--;
        for (int i = 0; i < session.length(); i++) {
            char c = session.charAt(i);
            if (c == '%' || c == '\0' || i >= end) {
                key.append('%');
                String hex = Integer.toHexString(c);
                for (int n = hex.length(); n < 2; n++) key.append('0');
                key.append(hex);
            } else key.append(c);
        }
        return key.toString();
    }
}
