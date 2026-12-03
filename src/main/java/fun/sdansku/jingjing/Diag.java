package fun.sdansku.jingjing;

import android.content.SharedPreferences;
import android.util.Log;

/**
 * 诊断日志总开关。
 *
 * <p>默认关闭：平时只留业务日志（发送结果、错误）。排查问题（缓存命中、工具调用、
 * 门禁拒绝、附件探测）时把 {@code agent_config} 里的 {@code wechat_diag_log} 设为 true，
 * 重启模块即可打开；钩子侧的开关随 cfg 帧下发。
 */
final class Diag {

    /** 配置键（与钩子侧共用）。 */
    static final String KEY = "wechat_diag_log";

    private static volatile boolean on = false;

    private Diag() {
    }

    /** 每次推配置时刷新。 */
    static void bind(SharedPreferences prefs) {
        on = prefs != null && prefs.getBoolean(KEY, false);
    }

    static boolean on() {
        return on;
    }

    /** 诊断日志；关闭时什么都不做。 */
    static void log(String tag, String message) {
        if (on) {
            Log.i(tag, message);
        }
    }
}