package fun.sdansku.jingjing;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 文件与表情的导入流程：知识库文档、聊天附件、表情图片。
 *
 * 从 {@link MainActivity} 拆出来是因为这一块的共同点是「拿到一个 Uri，校验、限量读进内存、再交给后续」，
 * 生命周期与页面无关；活动本身只把结果回传给界面。
 * 所有入口都先做大小与类型校验——内容是外部输入。
 */
final class FileImport {
    /** 宿主活动：结果回传与后台线程在那边。 */
    private final MainActivity activity;

    /** 绑定宿主活动。 */
    FileImport(MainActivity activity /* 宿主活动 */) {
        this.activity = activity;
    }

    void importKnowledgeDocument(Uri uri, String scope) {
        MemoryStore ms = new MemoryStore(activity);
        try {
            String name = displayName(uri);
            byte[] raw = readBoundedDocument(uri, KnowledgeImporter.MAX_FILE_BYTES);
            KnowledgeImporter.Result result = KnowledgeImporter.importDocument(
                    activity, ms, name, raw, scope);
            activity.runOnUiThread(() -> { activity.status.publishStatus(); activity.status.publishControlData(); });
            activity.toast("已导入「" + name + "」：" + result.chunks
                    + " 个知识片段，可由本地同义词与关键词检索", false);
        } catch (Exception e) {
            String message = e.getMessage();
            activity.toast("导入失败：" + (message == null || message.trim().isEmpty()
                    ? e.getClass().getSimpleName() : message), true);
        } finally {
            ms.close();
        }
    }

    String displayName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = activity.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.trim().isEmpty()) return value.trim();
                }
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (cursor != null) try { cursor.close(); } catch (RuntimeException ignored) {}
        }
        return uri == null ? "" : uri.getLastPathSegment();
    }

    byte[] readBoundedDocument(Uri uri, int maxBytes) throws IOException {
        InputStream in = activity.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("无法打开所选文件。");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                total += count;
                if (total > maxBytes) throw new IOException("文件超过 20 MB 上限。");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } finally {
            try { in.close(); } catch (IOException ignored) {}
            try { out.close(); } catch (IOException ignored) {}
        }
    }

    /** 主线程起 SAF 选择器；结果在 onActivityResult(REQ_IMPORT_EMOJI) 处理。 */
    void launchEmojiImport(final String id, final String name) {
        activity.runOnUiThread(() -> {
            if (activity.destroyed) {
                emojiImportResult(id, false, "界面已关闭");
                return;
            }
            activity.pendingEmojiId = id == null ? "" : id;
            activity.pendingEmojiName = name == null ? "" : name.trim();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("image/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                activity.startActivityForResult(i, MainActivity.REQ_IMPORT_EMOJI);
            } catch (RuntimeException e) {
                emojiImportResult(activity.pendingEmojiId, false, "系统图片选择器不可用");
            }
        });
    }

    /** 后台线程：读 SAF 字节（上限 12MB）→ EmojiLibrary.importImage（原图 + 缩略图 + 索引）。 */
    void importEmojiFromUri(final Uri uri, final String reqId, final String name) {
        activity.emojiOps.execute(() -> {
            String account = EmojiLibrary.normalizeAccount(
                    activity.getSharedPreferences("agent_config", Context.MODE_PRIVATE).getString("wechat_account", ""));
            EmojiLibrary lib = null;
            try {
                byte[] raw = MediaLibrary.readUriBytes(activity, uri, EmojiLibrary.MAX_SRC_BYTES);
                lib = new EmojiLibrary(activity, account);
                EmojiLibrary.Item item = lib.importImage(activity, raw, name);
                if (item == null) {
                    emojiImportResult(reqId, false, "无法解码该图片或图片超过 12MB");
                    return;
                }
                JSONObject data = new JSONObject()
                        .put("message", "已导入「" + item.name + "」（" + (item.bytes / 1024) + "KB）")
                        .put("md5", item.md5)
                        .put("item", item.toJson())
                        .put("account", account);
                emojiEmit(reqId, "import", true, data, null);
                activity.runOnUiThread((activity.status::publishControlData));
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                emojiImportResult(reqId, false, "导入失败：" + msg);
            } finally {
                if (lib != null) try { lib.close(); } catch (Exception ignored) {}
            }
        });
    }

    void emojiImportResult(String reqId, boolean ok, String error) {
        JSONObject data = new JSONObject();
        try { if (error != null) data.put("message", error); } catch (JSONException ignored) {}
        emojiEmit(reqId, "import", ok, data, error);
    }

    /** 与 NativeBridge.emojiOp 同格式回包，前端 __nativeEmoji → jingjing-emoji 一路复用。 */
    void emojiEmit(String reqId, String op, boolean ok, JSONObject data, String error) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("id", reqId == null ? "" : reqId).put("op", op).put("ok", ok);
            if (ok) resp.put("data", data == null ? new JSONObject() : data);
            else resp.put("error", error == null ? "操作失败" : error);
        } catch (JSONException ignored) { }
        activity.emit("__nativeEmoji", resp);
    }


    String readUtf8Uri(Uri uri, int maxBytes) throws Exception {
        InputStream in = activity.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("无法打开文件");
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) throw new IllegalArgumentException("备份文件超过 4MB 上限");
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } finally { try { in.close(); } catch (Exception ignored) {} }
    }
}
