package fun.sdansku.jingjing;

import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

/**
 * 服务级状态与广播：断线标记、联系人缓存同步、配置下发。
 *
 * 从这里开始只剩「把状态写进配置并发一条广播」，与消息处理、回复引擎无关，
 * 所以单独成类，让服务主类只保留生命周期与组件装配。
 */
final class ServiceStatus {
    /** 日志标签沿用服务日志。 */
    private static final String TAG = BridgeServer.TAG;
    /** 所属服务。 */
    private final WechatService service;

    /** 绑定所属服务。 */
    ServiceStatus(WechatService service /* 所属服务 */) {
        this.service = service;
    }

    /** 「· 版本 x.y」这类后缀；读不到就返回空串，不让日志崩掉。 */
    String versionSuffix() {
        try {
            String version = service.getPackageManager()
                    .getPackageInfo(service.getPackageName(), 0).versionName;
            return version == null || version.trim().isEmpty() ? "" : " · 版本 " + version.trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** 断线时清掉连接状态与微信版本，并刷新通知。 */
    void markDisconnected(String note /* 状态说明 */) {
        service.prefs().edit().putBoolean("wechat_connected", false)
                .putString("wechat_wxver", "").apply();
        service.status(note);
        service.notify.refresh();
    }

    /** 联系人清单回包：成功则落缓存，失败把原因带回界面。 */
    void handleContacts(JSONObject frame /* 联系人回包 */) {
        if (!frame.optBoolean("ok", false)) {
            String err /* 失败原因 */ = frame.optString("err", "获取联系人失败");
            Log.w(TAG, "contacts_sync fail err=" + err);
            notifyContactsReady(false, 0, err);
            return;
        }
        try {
            String account /* 回包所属账号 */ = frame.optString("account", "");
            org.json.JSONArray items /* 联系人条目 */ = frame.optJSONArray("items");
            int count /* 条目数 */ = items == null ? 0 : items.length();
            ContactStore.save(service, account, items);
            Log.i(TAG, "contacts_sync ok count=" + count);
            notifyContactsReady(true, count, "");
        } catch (Exception e) {
            Log.w(TAG, "contacts_sync save_err " + e.getClass().getSimpleName());
            notifyContactsReady(false, 0, "缓存保存失败");
        }
    }

    /** 联系人拉取结果广播。 */
    void notifyContactsReady(boolean ok /* 是否成功 */, int count /* 条数 */, String err /* 失败原因 */) {
        Intent intent = new Intent(WechatService.ACTION_CONTACTS_READY);
        intent.setPackage(service.getPackageName());
        intent.putExtra("ok", ok);
        intent.putExtra("count", count);
        intent.putExtra("err", err == null ? "" : err);
        service.sendBroadcast(intent);
    }

    /** 把当前配置推给微信侧。 */
    void pushCurrentCfg() {
        SharedPreferences prefs = service.prefs();
        service.bridge.pushCfg(
                prefs.getBoolean("wechat_enabled", false),
                prefs.getString("wechat_allow", ""),
                prefs.getBoolean("wechat_image", true),
                prefs.getBoolean("wechat_voice", true),
                prefs.getBoolean("wechat_emoji", true),
                prefs.getBoolean("wechat_pat", true),
                prefs.getBoolean("wechat_pat_back", true),
                prefs.getBoolean("wechat_keep_alive", true),
                prefs.getBoolean("wechat_quote_reply", true),
                prefs.getInt("wechat_pat_back_chance", 100),
                0,
                0);   // 打字延迟挪到模块侧（前台服务不被冻结）；hook 在后台一睡就慢好几秒
    }
}