package fun.sdansku.jingjing;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * 表情管理页的原生侧路由（对应前端 window.Native.emojiOp）。
 *
 * 读操作直接查库；写操作落库后按需广播给 WechatService 触发同步/打标。
 * 这里**不发送任何表情**，也不读聊天内容。
 */
final class EmojiOps {

    private static final String TAG = BridgeServer.TAG;

    private EmojiOps() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("agent_config", Context.MODE_PRIVATE);
    }

    private static String account(Context ctx) {
        return EmojiLibrary.normalizeAccount(prefs(ctx).getString("wechat_account", ""));
    }

    /** @return 成功时返回 data；失败返回 {"_error": "..."} */
    static JSONObject handle(Context ctx, JSONObject req) {
        String op = req.optString("op", "");
        try {
            switch (op) {
                case "page": return page(ctx, req);
                case "detail": return detail(ctx, req);
                case "refresh": return refresh(ctx);
                case "favorite": return favorite(ctx, req);
                case "unfavorite": return unfavorite(ctx, req);
                case "tags": return tags(ctx, req);
                case "memberships": return memberships(ctx, req);
                case "album.create": return albumCreate(ctx, req);
                case "album.rename": return albumRename(ctx, req);
                case "album.delete": return albumDelete(ctx, req);
                case "tag.start": case "tag.pause": case "tag.resume":
                case "tag.cancel": case "tag.one": return tagging(ctx, op, req);
                case "settings": return settings(ctx, req);
                case "cache.clear": return cacheClear(ctx);
                // import 在 MainActivity.NativeBridge.emojiOp 里被提前截住（需要 Activity 起 SAF），
                // 走到这里说明是从别处（例如服务端 selftest）调进来的，直接说明原因。
                case "import": return error("手动导入需要在鲸鲸主界面里发起（系统选图器绑定 Activity）");
                default: return null;
            }
        } catch (Exception e) {
            Log.w(TAG, "emoji_op_fail " + op + " " + e.getClass().getSimpleName());
            JSONObject err = new JSONObject();
            try { err.put("_error", "操作失败：" + e.getClass().getSimpleName()); } catch (Exception ignored) {}
            return err;
        }
    }

    private static JSONObject page(Context ctx, JSONObject req) throws Exception {
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            String view = req.optString("view", "favorites");
            String filter = req.optString("filter", "all");
            String q = req.optString("q", "");
            int offset = Math.max(0, req.optInt("offset", 0));
            int limit = Math.max(1, Math.min(60, req.optInt("limit", 30)));
            long albumId = req.optLong("albumId", 0L);

            JSONArray items;
            int total;
            if (albumId > 0) {
                items = decorate(EmojiUtil.toJson(lib.albumItems(albumId, offset, limit)));
                total = lib.albums().size(); // 专辑详情用 count 展示，这里不追求精确分页总数
                total = items.length() + offset;
            } else {
                items = decorate(EmojiUtil.toJson(lib.list(filter, q, offset, limit)));
                total = lib.count(filter, q);
            }
            JSONArray albums = new JSONArray();
            for (EmojiAlbums.Album a : lib.albums()) albums.put(a.toJson());

            JSONObject job = new JSONObject(
                    prefs(ctx).getString(EmojiTagging.KEY_JOB, "{}"));
            JSONObject out = new JSONObject()
                    .put("items", items)
                    .put("total", total)
                    .put("stats", lib.stats())
                    .put("albums", albums)
                    .put("job", job)
                    .put("settings", settingsJson(ctx))
                    .put("capability", capability(ctx))
                    .put("view", view);
            return out;
        } finally {
            lib.close();
        }
    }

    private static JSONObject detail(Context ctx, JSONObject req) throws Exception {
        String md5 = req.optString("md5", "");
        if (!EmojiLibrary.validMd5(md5)) return error("表情标识不合法");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            EmojiLibrary.Item item = lib.get(md5);
            if (item == null) return error("这个表情不在收藏库里");
            JSONArray albums = new JSONArray();
            for (EmojiAlbums.Album a : lib.albums()) albums.put(a.toJson());
            JSONArray ids = new JSONArray();
            for (Long id : lib.albumIdsOf(md5)) ids.put(id.longValue());
            return new JSONObject().put("item", decorateOne(item.toJson()))
                    .put("albumIds", ids).put("albums", albums);
        } finally {
            lib.close();
        }
    }

    /** 同步微信收藏表情列表（只登记元数据；原图加密读不到的会标注原因）。 */
    private static JSONObject refresh(Context ctx) throws Exception {
        if (!prefs(ctx).getBoolean("wechat_connected", false)) {
            return error("微信未连接，先打开微信");
        }
        Intent i = new Intent(ctx, WechatService.class)
                .setAction(WechatService.ACTION_FETCH_EMOJI);
        ctx.startService(i);
        return new JSONObject().put("message", "已请求同步微信收藏表情");
    }

    private static JSONObject favorite(Context ctx, JSONObject req) throws Exception {
        String md5 = req.optString("md5", "");
        if (!EmojiLibrary.validMd5(md5)) return error("表情标识不合法");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            lib.upsertMeta(md5, req.optString("name", ""), EmojiLibrary.SOURCE_FAVORITE, 0);
            // 收藏即自动打标：仅在 AI 已授权时触发（图片要上传模型）；
            // 打不了（没图/没模型）会在 tagOne 里直接标 failed 放弃，不再挂 pending。
            try {
                android.content.SharedPreferences _p = prefs(ctx);
                if (_p.getBoolean("wechat_emoji_ai_on", false)
                        && _p.getBoolean("wechat_emoji_tag_auto", true)) {
                    Intent _i = new Intent(ctx, WechatService.class)
                            .setAction(WechatService.ACTION_EMOJI_TAG_ONE);
                    _i.putExtra("md5", md5);
                    ctx.startService(_i);
                }
            } catch (Throwable ignored) {}
            return new JSONObject().put("message", "已加入收藏库");
        } finally {
            lib.close();
        }
    }

    private static JSONObject unfavorite(Context ctx, JSONObject req) throws Exception {
        if (!req.optBoolean("confirm", false)) {
            return error("需要确认后才会取消收藏");
        }
        String md5 = req.optString("md5", "");
        if (!EmojiLibrary.validMd5(md5)) return error("表情标识不合法");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            boolean ok = lib.removeWithLocal(ctx, md5);
            return new JSONObject().put("message", ok
                    ? "已从收藏库移除（手动导入的本地副本已清理，微信里的原图不会被删除）"
                    : "收藏库里没有这条");
        } finally {
            lib.close();
        }
    }

    private static JSONObject tags(Context ctx, JSONObject req) throws Exception {
        String md5 = req.optString("md5", "");
        if (!EmojiLibrary.validMd5(md5)) return error("表情标识不合法");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            boolean ok = lib.updateTags(md5, req.optString("tags", ""), req.optString("desc", ""));
            return new JSONObject().put("message", ok ? "标签已保存（之后不会被自动打标覆盖）" : "没找到这个表情");
        } finally {
            lib.close();
        }
    }

    private static JSONObject memberships(Context ctx, JSONObject req) throws Exception {
        String md5 = req.optString("md5", "");
        if (!EmojiLibrary.validMd5(md5)) return error("表情标识不合法");
        JSONArray arr = req.optJSONArray("albumIds");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            java.util.Set<Long> want = new java.util.HashSet<>();
            if (arr != null) for (int i = 0; i < arr.length(); i++) want.add(arr.optLong(i));
            for (EmojiAlbums.Album a : lib.albums()) {
                if (want.contains(a.id)) lib.addToAlbum(a.id, md5);
                else lib.removeFromAlbum(a.id, md5);
            }
            return new JSONObject().put("message", "专辑归属已更新");
        } finally {
            lib.close();
        }
    }

    private static JSONObject albumCreate(Context ctx, JSONObject req) throws Exception {
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            long id = lib.createAlbum(req.optString("name", ""));
            return id > 0 ? new JSONObject().put("id", id).put("message", "专辑已创建")
                    : error("专辑名重复或为空");
        } finally {
            lib.close();
        }
    }

    private static JSONObject albumRename(Context ctx, JSONObject req) throws Exception {
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            boolean ok = lib.renameAlbum(req.optLong("albumId", 0), req.optString("name", ""));
            return new JSONObject().put("message", ok ? "已重命名" : "重命名失败（重名或不存在）");
        } finally {
            lib.close();
        }
    }

    private static JSONObject albumDelete(Context ctx, JSONObject req) throws Exception {
        if (!req.optBoolean("confirm", false)) return error("需要确认后才会删除专辑");
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            boolean ok = lib.deleteAlbum(req.optLong("albumId", 0));
            return new JSONObject().put("message", ok
                    ? "专辑已删除（收藏表情和微信原图都还在）"
                    : "专辑不存在");
        } finally {
            lib.close();
        }
    }

    private static JSONObject tagging(Context ctx, String op, JSONObject req) {
        String action;
        if ("tag.start".equals(op)) action = WechatService.ACTION_EMOJI_TAG_START;
        else if ("tag.pause".equals(op)) action = WechatService.ACTION_EMOJI_TAG_PAUSE;
        else if ("tag.resume".equals(op)) action = WechatService.ACTION_EMOJI_TAG_RESUME;
        else if ("tag.cancel".equals(op)) action = WechatService.ACTION_EMOJI_TAG_CANCEL;
        else action = WechatService.ACTION_EMOJI_TAG_ONE;

        if (!prefs(ctx).getBoolean("wechat_emoji_ai_on", false)) {
            return error("未启用 AI 打标：请在设置里阅读说明并开启");
        }
        Intent i = new Intent(ctx, WechatService.class).setAction(action);
        if ("tag.start".equals(op)) i.putExtra("retryFailed", req.optBoolean("retryFailed", false));
        if ("tag.one".equals(op)) i.putExtra("md5", req.optString("md5", ""));
        ctx.startService(i);
        JSONObject out = new JSONObject();
        try { out.put("message", "已提交"); } catch (Exception ignored) {}
        return out;
    }

    private static JSONObject settings(Context ctx, JSONObject req) throws Exception {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (req.has("autoOn")) ed.putBoolean("wechat_emoji_fav_on", req.optBoolean("autoOn", false));
        if (req.has("receive")) ed.putBoolean("wechat_emoji_fav_receive", req.optBoolean("receive", true));
        if (req.has("send")) ed.putBoolean("wechat_emoji_fav_self", req.optBoolean("send", false));
        if (req.has("dedupe")) ed.putBoolean("wechat_emoji_fav_dedupe", req.optBoolean("dedupe", true));
        if (req.has("scopes")) {
            JSONArray arr = req.optJSONArray("scopes");
            StringBuilder sb = new StringBuilder();
            if (arr != null) {
                for (int i = 0; i < arr.length() && sb.length() < 4000; i++) {
                    String s = arr.optString(i, "").trim();
                    if (s.isEmpty() || s.contains("\n")) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(s);
                }
            }
            ed.putString("wechat_emoji_fav_scope", sb.toString());
        }
        if (req.has("observe")) ed.putBoolean("wechat_emoji_observe", req.optBoolean("observe", false));
        if (req.has("aiConsent")) ed.putBoolean("wechat_emoji_ai_on", req.optBoolean("aiConsent", false));
        if (req.has("tagAuto")) ed.putBoolean("wechat_emoji_tag_auto", req.optBoolean("tagAuto", true));
        if (req.has("sendChance")) {
            ed.putInt("wechat_emoji_send_chance",
                    EmojiSendPolicy.clampChance(req.optInt("sendChance",
                            EmojiSendPolicy.DEFAULT_CHANCE)));
        }
        if (req.has("sendFallback")) {
            ed.putBoolean("wechat_emoji_send_fallback", req.optBoolean("sendFallback", true));
        }
        if (req.has("sendDebug")) {
            ed.putBoolean("wechat_emoji_send_debug", req.optBoolean("sendDebug", false));
        }
        ed.apply();
        return new JSONObject().put("settings", settingsJson(ctx))
                .put("message", "设置已保存并立即生效");
    }

    private static JSONObject cacheClear(Context ctx) throws Exception {
        EmojiLibrary lib = new EmojiLibrary(ctx, account(ctx));
        try {
            int n = lib.clearThumbCache(ctx);
            return new JSONObject().put("message", "已清理 " + n + " 张缩略图缓存（收藏记录、标签、专辑、微信原图都不受影响）");
        } finally {
            lib.close();
        }
    }

    private static JSONObject settingsJson(Context ctx) throws Exception {
        SharedPreferences p = prefs(ctx);
        JSONArray scopes = new JSONArray();
        String raw = p.getString("wechat_emoji_fav_scope", "").trim();
        if (!raw.isEmpty()) {
            for (String s : raw.split("[\n,]+")) {
                if (!s.trim().isEmpty()) scopes.put(s.trim());
            }
        }
        return new JSONObject()
                .put("autoOn", p.getBoolean("wechat_emoji_fav_on", false))
                .put("receive", p.getBoolean("wechat_emoji_fav_receive", true))
                .put("send", p.getBoolean("wechat_emoji_fav_self", false))
                .put("dedupe", p.getBoolean("wechat_emoji_fav_dedupe", true))
                .put("scopes", scopes)
                .put("observe", p.getBoolean("wechat_emoji_observe", false))
                .put("aiConsent", p.getBoolean("wechat_emoji_ai_on", false))
                .put("tagAuto", p.getBoolean("wechat_emoji_tag_auto", true))
                .put("sendChance", EmojiSendPolicy.clampChance(
                        p.getInt("wechat_emoji_send_chance", EmojiSendPolicy.DEFAULT_CHANCE)))
                .put("sendFallback", p.getBoolean("wechat_emoji_send_fallback", true))
                .put("sendDebug", p.getBoolean("wechat_emoji_send_debug", false));
    }

    private static JSONObject capability(Context ctx) throws Exception {
        SharedPreferences p = prefs(ctx);
        boolean connected = p.getBoolean("wechat_connected", false);
        String wxver = p.getString("wechat_wxver", "");
        boolean compatible = wxver.isEmpty() || wxver.startsWith("8.0.78") || wxver.startsWith("8.0.79");
        String note;
        if (!connected) note = "微信未连接：收藏同步与聊天候选都不可用";
        else if (!compatible) note = "当前微信 " + wxver + " 未验证，仅 8.0.78/8.0.79 适配";
        else note = "微信 " + wxver + " 已连接；收藏表情的原图在本地是加密的，"
                + "缩略图与 AI 打标请用「从聊天中收藏」或手动导入";
        return new JSONObject()
                .put("connected", connected)
                .put("compatible", compatible)
                .put("account", p.getString("wechat_account", ""))
                .put("wxver", wxver)
                .put("note", note);
    }

    /** 前端要 sources 数组与 favorite 标记；库里只有单个 source，这里补齐。 */
    private static JSONArray decorate(JSONArray items) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null) out.put(decorateOne(o));
        }
        return out;
    }

    private static JSONObject decorateOne(JSONObject o) {
        try {
            String source = o.optString("source", EmojiLibrary.SOURCE_FAVORITE);
            JSONArray sources = new JSONArray();
            if (EmojiLibrary.SOURCE_FAVORITE.equals(source) || EmojiLibrary.SOURCE_CHAT.equals(source)) {
                sources.put(source);
            } else {
                sources.put(source);
            }
            o.put("sources", sources);
            o.put("favorite", true);
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject error(String message) {
        JSONObject o = new JSONObject();
        try { o.put("_error", message); } catch (Exception ignored) {}
        return o;
    }
}