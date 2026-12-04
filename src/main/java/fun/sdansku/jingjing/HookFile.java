package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

import de.robv.android.xposed.XposedBridge;

/**
 * 微信侧接收 send_file 帧：把内容落到微信自己的外部缓存目录，再走原生发送。
 *
 * <p>与图片链路共用同一套混淆入口（pa0.w service + la0.g param），
 * 文件入口的字段名/标记在 8.0.79 里是混淆的，因此这里先做落盘与探测，
 * 真实调用点由 probeSignatures() 打印的候选决定（一次性，结果只进日志）。
 */
final class HookFile {

    /** 单文件上限：2MB（与工具侧一致）。 */
    static final int MAX_BYTES = 2 * 1024 * 1024;

    /** 允许的后缀白名单。 */
    static final java.util.Set<String> ALLOWED_SUFFIX = new java.util.HashSet<>(
            java.util.Arrays.asList("txt", "md", "csv", "json", "log"));

    private HookFile() {
    }

    static void deliverFile(final String id, final String talker, final String name, final String b64) {
        if (id.isEmpty() || talker.isEmpty() || b64.isEmpty()) {
            HookAck.sendAck(id, false, "文件名或内容为空");
            return;
        }
        HookState.sendJobs.execute(() -> {
            String state = "文件发送未确认";
            boolean ok = false;
            try {
                String currentAccount = HookState.context.getSharedPreferences("com.tencent.mm_preferences", Context.MODE_PRIVATE)
                        .getString("login_weixin_username", "");
                if (!WechatHook.allowHit(HookState.allowed, currentAccount, talker)) {
                    XposedBridge.log("鲸鲸: 拒发文件(非白名单)");
                    HookAck.sendAck(id, false, "不在白名单");
                    return;
                }
                String safe = sanitize(name);
                String suffix = suffixOf(safe);
                if (!ALLOWED_SUFFIX.contains(suffix)) {
                    HookAck.sendAck(id, false, "不允许的文件类型:" + suffix);
                    return;
                }
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                    HookAck.sendAck(id, false, "文件为空或超过 2MB");
                    return;
                }
                File base = HookState.context.getExternalCacheDir();
                if (base == null) base = HookState.context.getCacheDir();
                File dir = new File(base, "jingjing_docs" + File.separator + System.currentTimeMillis());
                if (!dir.mkdirs() && !dir.isDirectory()) {
                    throw new java.io.IOException("mkdir failed");
                }
                File out = new File(dir, safe);
                try (FileOutputStream fos = new FileOutputStream(out, false)) {
                    fos.write(bytes);
                    fos.flush();
                }
                final String path = out.getAbsolutePath();
                XposedBridge.log("鲸鲸: file_saved bytes=" + bytes.length + " name=" + safe);

                final boolean[] done = new boolean[1];
                final Throwable[] err = new Throwable[1];
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                HookState.main.post(() -> {
                    try {
                        done[0] = sendFileNative(talker, path, safe);
                    } catch (Throwable t) {
                        err[0] = t;
                    } finally {
                        latch.countDown();
                    }
                });
                latch.await(8, java.util.concurrent.TimeUnit.SECONDS);
                if (err[0] != null) throw err[0];
                ok = done[0];
                state = ok ? "文件已提交发送" : "文件已落盘但发送入口未确认（见 fileprobe 日志）";
            } catch (Throwable t) {
                state = "文件发送异常:" + t.getClass().getSimpleName();
                XposedBridge.log("鲸鲸: send_file fail " + t.getClass().getSimpleName() + " " + t.getMessage());
            }
            HookAck.sendAck(id, ok, state);
        });
    }

    /** 抓 HTTP 层 URL：只看 CDN 相关，用于确认文件下载是否经过 Java 网络栈。 */
    static void hookHttpUrls() {
        try {
            XposedBridge.hookAllMethods(java.net.URL.class, "openConnection",
                    new de.robv.android.xposed.XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                if (!HookState.diag) return;
                                String u = String.valueOf(p.thisObject);
                                if (u.contains("cdn.weixin") || u.contains("encrypted_query_param")
                                        || u.contains("/c2c")) {
                                    XposedBridge.log("鲸鲸: http_url " + u);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            XposedBridge.log("鲸鲸: http_hook ok");
        } catch (Throwable t) {
            XposedBridge.log("鲸鲸: http_hook fail " + t.getClass().getSimpleName());
        }
    }

    /** 关注的文件后缀：只自动回读这些类型的下载结果。 */
    private static final java.util.Set<String> WATCH_SUFFIX = new java.util.HashSet<>(
            java.util.Arrays.asList("md", "txt", "csv", "json", "log", "docx", "pdf", "xlsx", "zip"));

    /**
     * hook 下载参数对象：微信点开文件/图片时会构造 d70.c(fileMsg, mediaId, downloadPath)，
     * 从这里拿到"文件将要落到哪"，随后轮询该路径，出现即回读。
     */
    static void hookDownloadParams() {
        if (HookState.dlWatched) return;
        HookState.dlWatched = true;
        try {
            Class<?> c = de.robv.android.xposed.XposedHelpers.findClass("d70.c", HookState.loader);
            de.robv.android.xposed.XposedBridge.hookAllConstructors(c, new de.robv.android.xposed.XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object o = de.robv.android.xposed.XposedHelpers.getObjectField(p.thisObject, "f252401c");
                        if (!(o instanceof String)) return;
                        String _p = (String) o;
                        try {
                            if (!HookState.diag) return;
                            StackTraceElement[] st = new Throwable().getStackTrace();
                            StringBuilder sb = new StringBuilder("鲸鲸: dl_stack path=" + _p);
                            for (int i = 0; i < Math.min(12, st.length); i++) {
                                sb.append(" | ").append(st[i].getClassName()).append('.').append(st[i].getMethodName());
                            }
                            XposedBridge.log(sb.toString());
                        } catch (Throwable ignored) {
                        }
                        watchDownloaded(_p);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("鲸鲸: dl_hook ok");
        } catch (Throwable t) {
            XposedBridge.log("鲸鲸: dl_hook fail " + t.getClass().getSimpleName());
        }
    }

    /** 轮询下载目标路径；文件稳定出现后读取并回传模块。 */
    static void watchDownloaded(final String path) {
        if (path == null || path.isEmpty()) return;
        String lower = path.toLowerCase();
        int dot = lower.lastIndexOf('.');
        String suffix = dot < 0 ? "" : lower.substring(dot + 1);
        if (!WATCH_SUFFIX.contains(suffix)) return;
        if (!HookState.dlSeen.add(path)) return;
        if (HookState.dlSeen.size() > 200) HookState.dlSeen.clear();
        XposedBridge.log("鲸鲸: dl_watch path=" + path);
        new Thread(() -> {
            try {
                File f = new File(path);
                long last = -1L;
                int stable = 0;
                for (int i = 0; i < 80; i++) {
                    Thread.sleep(500);
                    if (f.exists() && f.length() > 0) {
                        if (f.length() == last) {
                            if (++stable >= 2) break;
                        } else {
                            stable = 0;
                            last = f.length();
                        }
                    }
                }
                if (!f.exists() || f.length() <= 0) {
                    XposedBridge.log("鲸鲸: dl_miss " + path);
                    return;
                }
                long len = f.length();
                if (len > 8L * 1024 * 1024) {
                    XposedBridge.log("鲸鲸: dl_too_big " + len);
                    return;
                }
                byte[] raw = new byte[(int) len];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int off = 0;
                    while (off < raw.length) {
                        int r = in.read(raw, off, raw.length - off);
                        if (r < 0) break;
                        off += r;
                    }
                }
                org.json.JSONObject ff = new org.json.JSONObject();
                ff.put("t", "file");
                ff.put("name", f.getName());
                ff.put("b64", Base64.encodeToString(raw, Base64.NO_WRAP));
                if (HookState.net.connected) HookState.net.send(ff.toString());
                XposedBridge.log("鲸鲸: dl_auto_read name=" + f.getName() + " bytes=" + raw.length);
            } catch (Throwable t) {
                XposedBridge.log("鲸鲸: dl_watch fail " + t.getClass().getSimpleName());
            }
        }, "jingjing-dlwatch").start();
    }

    /** 只保留安全字符，去掉任何路径成分。 */
    static String sanitize(String name) {
        if (name == null) return "file.txt";
        String n = name.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replace("..", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length() && sb.length() < 64; i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-') sb.append(c);
        }
        if (sb.length() == 0) return "file.txt";
        String out = sb.toString();
        if (out.startsWith(".") || out.indexOf('.') < 0) out = "file_" + out;
        return out;
    }

    static String suffixOf(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase();
    }

    /**
     * 原生发送入口。图片链路已经证明 pa0.w / la0.g 可用，文件入口需要现场确认，
     * 因此先打印候选签名，返回 false 让上层如实回执，不盲调未知方法（避免把微信进程搞崩）。
     */
    private static boolean sendFileNative(String talker, String path, String name) throws Throwable {
        ClassLoader cl = HookState.loader;
        Class<?> fileObjCls = de.robv.android.xposed.XposedHelpers.findClass(
                "com.tencent.mm.opensdk.modelmsg.WXFileObject", cl);
        Object fileObj = fileObjCls.newInstance();
        de.robv.android.xposed.XposedHelpers.callMethod(fileObj, "setFilePath", path);

        Class<?> msgCls = de.robv.android.xposed.XposedHelpers.findClass(
                "com.tencent.mm.opensdk.modelmsg.WXMediaMessage", cl);
        Object msg = msgCls.newInstance();
        de.robv.android.xposed.XposedHelpers.setObjectField(msg, "mediaObject", fileObj);
        de.robv.android.xposed.XposedHelpers.setObjectField(msg, "title", name);

        Class<?> k0Cls = de.robv.android.xposed.XposedHelpers.findClass(
                "com.tencent.mm.pluginsdk.model.app.k0", cl);
        java.lang.reflect.Method target = null;
        for (java.lang.reflect.Method m : k0Cls.getDeclaredMethods()) {
            if ("D".equals(m.getName()) && m.getParameterTypes().length == 6) {
                target = m;
                break;
            }
        }
        if (target == null) {
            XposedBridge.log("鲸鲸: file_send k0.D not found");
            return false;
        }
        target.setAccessible(true);
        Object ret = target.invoke(null, msg, "", "", talker, 3, null);
        int code = ret instanceof Integer ? ((Integer) ret).intValue() : -999;
        XposedBridge.log("鲸鲸: file_send ret=" + code + " talker=" + talker + " name=" + name);
        return code == 0;
    }

    /** 一次性探测：打印 pa0.w 与相关 param 类的方法签名，供定位真实文件入口。 */
    static void probeSignatures() {
        try {
            Class<?> serviceCls = de.robv.android.xposed.XposedHelpers.findClass("pa0.w", HookState.loader);
            int n = 0;
            for (java.lang.reflect.Method m : serviceCls.getDeclaredMethods()) {
                if (m.getName().length() > 12) continue;
                StringBuilder sb = new StringBuilder();
                for (Class<?> p : m.getParameterTypes()) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(p.getSimpleName());
                }
                if (sb.toString().contains("g")) {
                    XposedBridge.log("鲸鲸: fileprobe pa0.w#" + m.getName() + "(" + sb + ")");
                    n++;
                }
                if (n > 40) break;
            }
            for (String cn : new String[]{"la0.g", "la0.h", "la0.f"}) {
                try {
                    Class<?> c = de.robv.android.xposed.XposedHelpers.findClass(cn, HookState.loader);
                    for (java.lang.reflect.Constructor<?> ct : c.getDeclaredConstructors()) {
                        StringBuilder sb = new StringBuilder();
                        for (Class<?> p : ct.getParameterTypes()) {
                            if (sb.length() > 0) sb.append(',');
                            sb.append(p.getSimpleName());
                        }
                        XposedBridge.log("鲸鲸: fileprobe " + cn + "#<init>(" + sb + ")");
                    }
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        if (f.getType() == String.class) {
                            XposedBridge.log("鲸鲸: fileprobe " + cn + "." + f.getName() + ":String");
                        }
                    }
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        if (m.getName().equals("toString") || m.getName().equals("hashCode")) continue;
                        XposedBridge.log("鲸鲸: fileprobe " + cn + "#" + m.getName() + "()");
                    }
                } catch (Throwable ignored) {
                }
            }
            XposedBridge.log("鲸鲸: fileprobe done");
        } catch (Throwable t) {
            XposedBridge.log("鲸鲸: fileprobe fail " + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }
}