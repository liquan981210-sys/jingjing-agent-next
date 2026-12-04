package fun.sdansku.jingjing;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Narrow 8.0.79 text adapter. Signature references: FEAGLE Gateway, MIT.
 *  Talks to fun.sdansku.jingjing over a loopback TCP bridge (newline-delimited JSON). */
public final class WechatHook implements IXposedHookLoadPackage {
    /**
 * Where the bridge secret is provisioned by root (see tools/provision-HookState.token.sh). The first path lives in WeChat's own data dir, so only the WeChat UID (this process) and root can read it; the second is the module's own copy.
 */
    static final String[] TOKEN_PATHS={
            "/data/data/com.tencent.mm/files/jingjing.bridge.token",
            "/data/data/fun.sdansku.jingjing/files/bridge.token"
    };
    /** Empty means nothing is provisioned: the hook stays off instead of connecting open. */
    /** Versions this adapter was written against. Anything else fails closed: no hooks, no bridge. */
    /** Pushed by the service (cfg.img); image messages are ignored while false. */
    /** 只有全局「自动发送」开着，hook 才允许自己回拍（以前无视关闭/自动发送开关）。 */
    /** 入站 msgsource 里至少成功读到过一次 atuserlist，才启用严格 @ 判定。 */
    /** 最近一次本地发出消息的时间：之后 20 秒内加速心跳，等老师的下一条。 */
    /** 工具触发的拍一拍：等服务器回包再回 ack，保证「拍了再说」的顺序。 */
    /** 详细诊断日志（原始 XML、逐条捕获）：默认关闭，LSPosed 日志文件不归我们管，只能少写。 */

    /** DB 轮询兜底：群聊拍一拍不走消息 hook，直接从库里捞。 */
    /** Live WeChat ISQLiteDatabase (og5.k0) captured from MsgInfoStorage f9. */
    /** Cache of group chatroom -> bot display name in that group (chatroom.selfDisplayName). */
    /** Decoding and JPEG compression must never run on WeChat's message thread. */
    /** 发送与查库单独一个池：以前和图片编解码共用单线程，一张大图拉原图 7 秒会把回拍/查库全堵住。 */
    /** 微信表情解码链路缓存（拿到就不再反射查找；失败不缓存，下次重试）。 */
    private static volatile Class<?> emojiInfoCls;
    /** 解码链路判定为不可用（版本签名变了/服务类名变了）就别再逐条试，直接走磁盘回落。 */
    /** talker → 最近一条触发回复的消息 {svrId,from,text,ct}，回复时据此构造引用卡片。 */
    /** 按帧 id 精确绑定触发消息，防止群里回复延迟几秒后引用卡片指向别人刚发的最后一条。 */
    /** 10s filename dedup for image messages caught by multiple hook points. */
    /** 3s text dedup fallback when multiple hooks fire with different local msgId. */

    /** Loopback client. All socket IO stays on its own threads; callers only enqueue. */

    /** One connection to the module service. A new session never touches an older one. */
    static final class Session {
        /** 底层 TCP 连接。 */
        final Socket socket;
        /** WebSocket 帧层；替代原来的逐行读写。 */
        final WsFrame ws;
        volatile boolean closed;

        /** 构造即完成客户端 WS 握手；失败抛 IOException，由 Net 重连逻辑处理。 */
        Session(Socket socket)throws IOException{
            this.socket=socket;
            java.io.InputStream in=new java.io.BufferedInputStream(socket.getInputStream());
            java.io.OutputStream out=new java.io.BufferedOutputStream(socket.getOutputStream());
            WsHandshake.connect(in,out,"127.0.0.1",BridgeServer.PORT);
            this.ws=new WsFrame(in,out,true);
        }

        /** 发送一条 JSON 文本帧；失败返回 false。 */
        boolean write(String frame){
            if(closed)return false;
            return ws.writeText(frame);
        }

        /** 读一条完整消息；对端关闭返回 null。 */
        String readMessage()throws IOException{ return ws.readMessage(); }

        void markClosed(){closed=true;}
    }

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p)throws Throwable{
        if(HookState.APP.equals(p.packageName)){
            XposedHelpers.findAndHookMethod(HookState.APP+".MainActivity",p.classLoader,"moduleActive",XC_MethodReplacement.returnConstant(true));return;
        }
        if(!"com.tencent.mm".equals(p.packageName))return;
        // :push 进程持有真正的推送长连接（MMPushCore 在这里），只做 mars 活跃态锁定与心跳
        if("com.tencent.mm:push".equals(p.processName)){
            XposedHelpers.findAndHookMethod(Application.class,"attach",Context.class,new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam param){
                    try{
                        HookState.loader=p.classLoader;
                        HookKeepAlive.installMarsKeepActive(false);
                        XposedBridge.log("鲸鲸: :push 进程 mars 活跃态锁定完成");
                    }catch(Throwable t){XposedBridge.log("鲸鲸: :push 进程锁定失败 "+t.getClass().getSimpleName()+" "+t.getMessage());}
                }
            });
            return;
        }
        if(!"com.tencent.mm".equals(p.processName))return;
        XposedHelpers.findAndHookMethod(Application.class,"attach",Context.class,new XC_MethodHook(){
            @Override protected void afterHookedMethod(MethodHookParam param){
                if(HookState.context!=null)return;
                try{
                    Context c=(Context)param.args[0];
                    String wxver=String.valueOf(c.getPackageManager().getPackageInfo("com.tencent.mm",0).versionName);
                    if(!HookState.SUPPORTED.contains(wxver)){XposedBridge.log("鲸鲸: 微信版本 "+wxver+" 不在适配表，已停用");return;}
                    XposedBridge.log("鲸鲸: 微信版本 "+wxver+" 适配通过");
                    HookState.wxVersion=wxver;
                    HookState.context=(Context)param.thisObject;HookState.loader=c.getClassLoader();HookState.main=new Handler(Looper.getMainLooper());
                    HLog.bind(HookState.context.getSharedPreferences("agent_config",Context.MODE_PRIVATE));
                    HookState.started=System.currentTimeMillis();
                    HookInstall.install();HookState.net.start();
                    try{HookImageSend.ensureCdnHookEarly();}catch(Throwable ignored){}
                    try{HookFile.hookDownloadParams();}catch(Throwable ignored){}
                    try{HookFile.hookHttpUrls();}catch(Throwable ignored){}
                    // 发送入口观察：默认关闭，避免日常刷日志；需要重新定位时再打开
                    // try{hookSendProbe(HookState.loader);}catch(Throwable ignored){}
                    // 一次性探测：定位 8.0.79 的 sendFile / appattach 入口，结果只进日志
                    new Thread(()->{
                        try{Thread.sleep(4000);probeSendFileApis(HookState.loader);}catch(Throwable ignored){}
                        try{probeFileApis(HookState.loader);}catch(Throwable ignored){}
                        try{HookFile.probeSignatures();}catch(Throwable ignored){}
                        try{probeSendFileClasses(HookState.loader);}catch(Throwable ignored){}
                    },"jingjing-fileprobe").start();
                    HookKeepAlive.startPatPoll();
                    // 探针移出主线程且仅 Debug 级别运行，避免启动期在主线程扫 message 表引发 ANR
                    if(HLog.isDebug()){
                        new Thread(()->{
                            try{Thread.sleep(8000);HookPat.probePat("boot");}catch(Throwable ignored){}
                            try{Thread.sleep(5000);HookProbe.probeQuote();}catch(Throwable ignored){}
                        },"jingjing-probe").start();
                    }
                    HookState.main.postDelayed(()->{if(HookState.hooked.isEmpty())HookInstall.install();},5000);

                }catch(Throwable t){XposedBridge.log("鲸鲸: 初始化失败 "+t.getClass().getSimpleName());}
            }
        });
    }

    /** 一次发送动作：返回本地 msgId（拿不到返回 0），失败抛异常。 */
    interface SendAction{
        long run() throws Throwable;
    }

    /** 发送最终结果回调（成功=已提交微信队列；失败=重试一次仍不行）。在后台线程调用。 */
    interface SendDone{
        void done(boolean ok,long msgId);
    }

    /**
 * 统一发送入口：执行 → 抛异常就隔 600ms 重试一次 → 拿到本地 msgId 的 20 秒后回查 status。 之前每个 deliverXxx 各写一套 try/catch，失败处理不一致，出现过「以为发了其实没发」。
 */

    /**
 * 同上，带完成回调：重试被排到 600ms 之后，所以「到底成没成」必须在回调里收尾， 不能像以前那样同步 return 一个 boolean（那样调用方会在重试还没跑时就把 ack 发出去）。 done 在后台线程（HookState.sendJobs）回调。
 */

    /** 原型探测：枚举微信 dex 中与文件上传/发送相关的类名，日志输出，用于判断能否复刻 appattach 上传。 */
    static void probeFileApis(ClassLoader cl){
        try{
            java.util.Set<String> hits=new java.util.TreeSet<>();
            java.lang.reflect.Field f=Class.forName("dalvik.system.BaseDexClassLoader",false,cl).getDeclaredField("pathList");
            f.setAccessible(true);
            Object pathList=f.get(cl);
            java.lang.reflect.Field de=pathList.getClass().getDeclaredField("dexElements");
            de.setAccessible(true);
            Object[] els=(Object[])de.get(pathList);
            for(Object el:els){
                java.lang.reflect.Field df=el.getClass().getDeclaredField("dexFile");
                df.setAccessible(true);
                Object dex=df.get(el);
                if(dex==null)continue;
                java.util.Enumeration<String> en=(java.util.Enumeration<String>)dex.getClass().getMethod("entries").invoke(dex);
                while(en!=null&&en.hasMoreElements()){
                    String n=en.nextElement();
                    if(n.contains("AppAttach")||n.contains("UploadFile")||n.contains("NetSceneUpload")
                        ||n.contains("DownloadFile")||n.contains("appattach")||n.contains("FileUpload")
                        ||n.contains("SendAppMsg")||n.contains("AppMessageUI")) hits.add(n);
                    if(hits.size()>300)break;
                }
            }
            XposedBridge.log("鲸鲸: fileapi_probe n="+hits.size());
            for(String h:hits)XposedBridge.log("鲸鲸: fileapi "+h);
            dumpClass(cl,"com.tencent.mm.pluginsdk.model.app.NetSceneUploadAppAttach");
        }catch(Throwable t){XposedBridge.log("鲸鲸: fileapi_probe fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    /** 反射 dump 一个类的构造/字段/方法签名，判断能否实例化。 */
    static void dumpClass(ClassLoader cl,String name){
        try{
            Class<?> c=Class.forName(name,false,cl);
            XposedBridge.log("鲸鲸: filecls "+name+" super="+(c.getSuperclass()==null?"":c.getSuperclass().getName()));
            for(java.lang.reflect.Constructor<?> k:c.getDeclaredConstructors()){
                XposedBridge.log("鲸鲸: filecls ctor("+sig(k.getParameterTypes())+")");
            }
            int fc=0;
            for(java.lang.reflect.Field fd:c.getDeclaredFields()){
                XposedBridge.log("鲸鲸: filecls field "+fd.getType().getName()+" "+fd.getName());
                if(++fc>80)break;
            }
            int mc=0;
            for(java.lang.reflect.Method mm:c.getDeclaredMethods()){
                if(mm.getDeclaringClass()!=c)continue;
                XposedBridge.log("鲸鲸: filecls method "+mm.getReturnType().getName()+" "+mm.getName()+"("+sig(mm.getParameterTypes())+")");
                if(++mc>80)break;
            }
        }catch(Throwable t){XposedBridge.log("鲸鲸: filecls fail "+name+" "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    static String sig(Class<?>[] ts){
        if(ts==null||ts.length==0)return "";
        StringBuilder sb=new StringBuilder();
        for(Class<?> t:ts){ if(sb.length()>0)sb.append(','); sb.append(t==null?"?":t.getName()); }
        return sb.toString();
    }

    /** 定位 AppMsgLogic.sendFile：先试已知类名，再扫类名含 appmsg 的类，dump 含 send / 首参 WXMediaMessage 的方法。 */
    static void probeSendFileApis(ClassLoader cl){
        try{
            String[] cands={"com.tencent.mm.pluginsdk.model.app.AppMsgLogic","com.tencent.mm.modelappbrand.AppMsgLogic"};
            for(String cn:cands) dumpSendMethods(cl,cn,"direct");
            java.util.Set<String> names=new java.util.TreeSet<>();
            try{
                java.lang.reflect.Field f=Class.forName("dalvik.system.BaseDexClassLoader",false,cl).getDeclaredField("pathList");
                f.setAccessible(true);
                Object pl=f.get(cl);
                java.lang.reflect.Field de=pl.getClass().getDeclaredField("dexElements");
                de.setAccessible(true);
                for(Object el:(Object[])de.get(pl)){
                    java.lang.reflect.Field df=el.getClass().getDeclaredField("dexFile");
                    df.setAccessible(true);
                    Object dex=df.get(el);
                    if(dex==null)continue;
                    java.util.Enumeration<String> en=(java.util.Enumeration<String>)dex.getClass().getMethod("entries").invoke(dex);
                    while(en!=null&&en.hasMoreElements()){
                        String n=en.nextElement(); String ln=n.toLowerCase();
                        if(ln.contains("appmsglogic")||ln.contains("appmsg")) names.add(n);
                        if(names.size()>60)break;
                    }
                }
            }catch(Throwable ignored){}
            XposedBridge.log("鲸鲸: sendfile_names n="+names.size());
            for(String n:names) dumpSendMethods(cl,n,"scan");
        }catch(Throwable t){XposedBridge.log("鲸鲸: sendfile_probe fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    /** 观察 pa0.w 的发送方法：只打印调用与参数类型，不改变行为，用于捕获真实发文件链路。 */
    static void hookSendProbe(ClassLoader cl){
        try{
            Class<?> c=XposedHelpers.findClass("pa0.w",cl);
            int n=0;
            for(final java.lang.reflect.Method m:c.getDeclaredMethods()){
                if(m.getName().startsWith("get")||m.getName().startsWith("set")
                        ||m.getName().equals("toString")||m.getName().equals("hashCode")) continue;
                XposedBridge.hookMethod(m,new XC_MethodHook(){
                    @Override protected void beforeHookedMethod(MethodHookParam p){
                        try{
                            StringBuilder sb=new StringBuilder("鲸鲸: sendprobe ").append(m.getName()).append("(");
                            for(Object a:p.args){
                                if(a==null){sb.append("null,");continue;}
                                String v=String.valueOf(a); if(v.length()>80) v=v.substring(0,80)+"…";
                            sb.append(a.getClass().getSimpleName()).append(':').append(v.replace('\n',' ')).append(',');
                            }
                            sb.append(')');
                            XposedBridge.log(sb.toString());
                        }catch(Throwable ignored){}
                    }
                });
                n++;
            }
            XposedBridge.log("鲸鲸: sendprobe hooked="+n);
        }catch(Throwable t){XposedBridge.log("鲸鲸: sendprobe fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    /** 扫 dex 里与「发文件/上传附件」相关的类，dump 构造器与方法签名（只读，不调用）。 */
    static void probeSendFileClasses(ClassLoader cl){
        try{
            java.util.Set<String> names=new java.util.TreeSet<>();
            java.lang.reflect.Field f=Class.forName("dalvik.system.BaseDexClassLoader",false,cl).getDeclaredField("pathList");
            f.setAccessible(true);
            Object pl=f.get(cl);
            java.lang.reflect.Field de=pl.getClass().getDeclaredField("dexElements");
            de.setAccessible(true);
            for(Object el:(Object[])de.get(pl)){
                java.lang.reflect.Field df=el.getClass().getDeclaredField("dexFile");
                df.setAccessible(true);
                Object dex=df.get(el);
                if(dex==null)continue;
                java.util.Enumeration<String> en=(java.util.Enumeration<String>)dex.getClass().getMethod("entries").invoke(dex);
                while(en!=null&&en.hasMoreElements()){
                    String n=en.nextElement();
                    if(n.contains("CgiSendFile")||n.contains("SendFileMsg")||n.contains("SendFileTask")
                        ||n.contains("UploadAppAttach")||n.contains("NetSceneUpload")||n.contains("SendAppMsg")
                        ||n.contains("AppAttachUpload")||n.contains("FileUploadMsg")) names.add(n);
                    if(names.size()>40)break;
                }
            }
            XposedBridge.log("鲸鲸: sfclass n="+names.size());
            int dumped=0;
            for(String n:names){
                try{
                    Class<?> c=Class.forName(n,false,cl);
                    StringBuilder sb=new StringBuilder("鲸鲸: sf "+n+" |");
                    for(java.lang.reflect.Constructor<?> ct:c.getDeclaredConstructors()){
                        sb.append(" <init>(");
                        Class<?>[] ps=ct.getParameterTypes();
                        for(int i=0;i<ps.length;i++){ if(i>0)sb.append(','); sb.append(ps[i].getSimpleName()); }
                        sb.append(")");
                    }
                    int mcount=0;
                    for(java.lang.reflect.Method m:c.getDeclaredMethods()){
                        String mn=m.getName().toLowerCase();
                        boolean interesting=mn.contains("send")||mn.contains("upload")||mn.contains("prepare")
                                ||mn.contains("do")||mn.contains("post")||mn.contains("create")||mn.contains("start");
                        if(!interesting&&mcount>0)continue;
                        if(!interesting)continue;
                        sb.append(" #").append(m.getName()).append("(");
                        Class<?>[] ps=m.getParameterTypes();
                        for(int i=0;i<ps.length;i++){ if(i>0)sb.append(','); sb.append(ps[i].getSimpleName()); }
                        sb.append(")->").append(m.getReturnType().getSimpleName());
                        if(++mcount>=10)break;
                    }
                    XposedBridge.log(sb.toString());
                    dumped++;
                    if(dumped>=25)break;
                }catch(Throwable ignored){}
            }
            XposedBridge.log("鲸鲸: sf done dumped="+dumped);
            try{ dumpClass(cl,"com.tencent.mm.pluginsdk.model.app.NetSceneUploadAppAttach"); }catch(Throwable ignored){}
        }catch(Throwable t){XposedBridge.log("鲸鲸: sf probe fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    static void dumpSendMethods(ClassLoader cl,String cn,String tag){
        try{
            Class<?> c=Class.forName(cn,false,cl);
            int n=0;
            for(java.lang.reflect.Method m:c.getDeclaredMethods()){
                String pn=m.getParameterTypes().length>0?m.getParameterTypes()[0].getName():"";
                if(m.getName().toLowerCase().contains("send")||pn.contains("WXMediaMessage")){
                    XposedBridge.log("鲸鲸: sendfile "+tag+" "+cn+"."+m.getName()+"("+sig(m.getParameterTypes())+") ret="+m.getReturnType().getName());
                    if(++n>40)break;
                }
            }
            if(n>0)XposedBridge.log("鲸鲸: sendfile_class "+cn+" hits="+n);
        }catch(Throwable t){XposedBridge.log("鲸鲸: sendfile_class "+cn+" fail "+t.getClass().getSimpleName());}
    }

    /** 暴力定位 sendFile：扫所有 dex 类，找「首参 WXMediaMessage、返回 int」的方法（与类名无关）。 */
    static void probeSendFileBrute(ClassLoader cl){
        try{
            java.util.List<String> all=new java.util.ArrayList<>();
            java.lang.reflect.Field f=Class.forName("dalvik.system.BaseDexClassLoader",false,cl).getDeclaredField("pathList");
            f.setAccessible(true);
            Object pl=f.get(cl);
            java.lang.reflect.Field de=pl.getClass().getDeclaredField("dexElements");
            de.setAccessible(true);
            for(Object el:(Object[])de.get(pl)){
                java.lang.reflect.Field df=el.getClass().getDeclaredField("dexFile");
                df.setAccessible(true);
                Object dex=df.get(el);
                if(dex==null)continue;
                java.util.Enumeration<String> en=(java.util.Enumeration<String>)dex.getClass().getMethod("entries").invoke(dex);
                while(en!=null&&en.hasMoreElements()){ all.add(en.nextElement()); if(all.size()>40000)break; }
            }
            XposedBridge.log("鲸鲸: sendfile_brute all="+all.size());
            int scanned=0,hits=0;
            for(String n:all){
                try{
                    Class<?> c=Class.forName(n,false,cl);
                    for(java.lang.reflect.Method m:c.getDeclaredMethods()){
                        Class<?>[] ps=m.getParameterTypes();
                        if(ps.length>=2&&ps[0]!=null
                                &&"com.tencent.mm.opensdk.modelmsg.WXMediaMessage".equals(ps[0].getName())
                                &&m.getReturnType()==int.class){
                            XposedBridge.log("鲸鲸: sendfile_brute "+n+"."+m.getName()+"("+sig(ps)+")");
                            hits++;
                        }
                    }
                    scanned++;
                }catch(Throwable ignored){}
            }
            XposedBridge.log("鲸鲸: sendfile_brute done scanned="+scanned+" hits="+hits);
        }catch(Throwable t){XposedBridge.log("鲸鲸: sendfile_brute fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    /** 宽特征定位 sendFile：扫所有类，找「返回 int、参数 5~7 个、含≥3个 String、含 int 参数」的方法。 */
    static void probeSendFileWide(ClassLoader cl){
        try{
            java.util.List<String> all=new java.util.ArrayList<>();
            java.lang.reflect.Field f=Class.forName("dalvik.system.BaseDexClassLoader",false,cl).getDeclaredField("pathList");
            f.setAccessible(true);
            Object pl=f.get(cl);
            java.lang.reflect.Field de=pl.getClass().getDeclaredField("dexElements");
            de.setAccessible(true);
            for(Object el:(Object[])de.get(pl)){
                java.lang.reflect.Field df=el.getClass().getDeclaredField("dexFile");
                df.setAccessible(true);
                Object dex=df.get(el);
                if(dex==null)continue;
                java.util.Enumeration<String> en=(java.util.Enumeration<String>)dex.getClass().getMethod("entries").invoke(dex);
                while(en!=null&&en.hasMoreElements()){ all.add(en.nextElement()); if(all.size()>40000)break; }
            }
            XposedBridge.log("鲸鲸: sendfile_wide all="+all.size());
            int scanned=0,hits=0;
            for(String n:all){
                try{
                    Class<?> c=Class.forName(n,false,cl);
                    for(java.lang.reflect.Method m:c.getDeclaredMethods()){
                        if(m.getReturnType()!=int.class)continue;
                        Class<?>[] ps=m.getParameterTypes();
                        if(ps.length<5||ps.length>7)continue;
                        int strs=0,ints=0;
                        for(Class<?> t:ps){ if(t==String.class)strs++; else if(t==int.class)ints++; }
                        if(strs>=3&&ints>=1){
                            XposedBridge.log("鲸鲸: sendfile_wide "+n+"."+m.getName()+"("+sig(ps)+")");
                            if(++hits>60)break;
                        }
                    }
                    scanned++;
                    if(hits>60)break;
                }catch(Throwable ignored){}
            }
            XposedBridge.log("鲸鲸: sendfile_wide done scanned="+scanned+" hits="+hits);
        }catch(Throwable t){XposedBridge.log("鲸鲸: sendfile_wide fail "+t.getClass().getSimpleName()+" "+t.getMessage());}
    }

    static final Set<String> SYS_USERS=new HashSet<>(Arrays.asList(
            "weixin","filehelper","fmessage","medianote","floatbottle","qmessage",
            "tmessage","newsapp","officialaccounts","voipapp","readerapp","blogapp",
            "qqmail","lbsapp","shakeapp","bottleapp","feedsapp","brandsessionholder",
            "notification_messages","notifymessage","appbrand_notify_message",
            "opencustomerservicemsg","holder","self","qqsync","exmail_tool",
            "linkedinplugin","facebookapp","qqfriend",
            "appbrandcustomerservicemsg","downloaderapp","schedule_message",
            "service_officialaccounts","masssendapp","chatroom_notice"));

    static boolean allowHit(Set<String> set,String account,String talker){
        return InboundWhitelist.allowHit(set, account, talker);
    }


    /** Tries full-res CDN download + WXGF decode first; falls back to thumbnail if anything fails. */

    // ---- Rich media outbound: send_img -> WeChat 8.0.79 pa0.w.Oj ----

    /**
     * 微信内置解码器：ni5.n0.c(c72.t).yj().E(EmojiInfo) → 明文图。
     * 反射异常一律吞掉（版本签名一变就是 NoSuchMethodError），返回 null 交给磁盘回落。
     */

    /**
     * EmojiInfo 的运行时类：先试未混淆名，再按「单 String 入参、返回类带 md5 字段」从存储类反推。
     * 只用来 new 一个按 md5 定位的对象，不依赖写死的混淆名。
     */
    static Class<?> emojiInfoClass(){
        Class<?> cached=emojiInfoCls;
        if(cached!=null)return cached;
        Class<?> found=null;
        try{found=XposedHelpers.findClass("com.tencent.mm.storage.emotion.EmojiInfo",HookState.loader);}
        catch(Throwable ignored){}
        if(found==null){
            Object st=HookEmojiDb.emojiStorage();
            if(st!=null){
                Method[] ms=st.getClass().getMethods();
                for(Method m:ms){
                    Class<?>[] ps=m.getParameterTypes();
                    if(ps.length!=1||ps[0]!=String.class)continue;
                    Class<?> rt=m.getReturnType();
                    if(rt==String.class||rt.isPrimitive()||rt==Void.TYPE||rt.isArray())continue;
                    if(HookXml.fieldExists(rt,"md5")){found=rt;break;}
                }
            }
        }
        if(found!=null)emojiInfoCls=found;
        return found;
    }

    /** 只有能解码的图才算数：PNG/JPEG/GIF/WEBP/BMP 头 + BitmapFactory 边界探测兜底。 */

    /** 全局 emoji key = EmojiInfo 表里 catalog=153 那条记录的 md5（前 16 字节 ASCII 为 AES-128-ECB 密钥）。 */

    /** 当前登录号的 wxid（不是微信号别名）；取不到时退回别名。 */


    /** 防自激：刚回拍完的一小段时间内，忽略自己回拍产生的本地回声记录。 */

    /** 最近一次回拍目标与时间：同一目标短窗口内不重复回拍（不同人连拍各回各的）。 */

    /**
 * 回拍：完全复刻微信 PatHandler 的发送链（nw3.j.d）。 yj(canPat) → Jj(suffix) → Kj(talker, self, user, suffix, nowSec, 0) 本地落记录拿 Pair → new mw3.b(pair, talker, user, 1) → s1.g(scene) 发 /cgi-bin/micromsg-bin/sendpat。
 */

    /**
 * manual=true 表示来自模型 pat_back 工具的请求。自动回拍在收到拍的 3 秒内必发一次， 模型生成通常更慢；手动请求若落在自动回拍后 20 秒内，说明已经回过了，直接吸收， 避免同一下被拍回两下。
 */
    /**
 * 回拍开关。当前实现（jw3.l.Kj + mw3.b/sendpat）实测无效： CGI 回 errType=0/errCode=0，但本地消息 msgSvrId 永远是 0，对方收不到。
 */

    /**
 * 首选：直接调微信自己的拍一拍处理器 nw3.j.d()。 它内部会走 yj(canPat) → Kj(本地记录) → new mw3.b(pair,talker,user,1) → 调度发送， 并注册超时回滚，等于用户真的在聊天页双击了头像，不用我们猜任何字段。
 */

    /** 兜底：手工 yj → Kj → mw3.b（PatHandler 调不动时用）。 */

    /** 每 3 秒从微信库里捞新的拍一拍消息，私聊/群聊都能覆盖。 */

    /**
 * 微信进程保活。微信退后台后 oom_adj 落到 cached(700)，息屏 deep doze 下闹钟被延后， 推送/同步要等拉前台才处理。
 */


    /**
 * 推送保活。两层： 1) hook MMStnManager.switchProcessActiveState(false)→true（若该版本走这条路径则长连接不降级）； 2) 主进程每 30 秒主动发一次 NetSceneSyncBatch（f61.a1，newsync），等价于微信回前台时的拉取， 不依赖长连接推送是否及时。
 */

    /** 心跳间隔：默认 10 秒，可在设置里调（10–120 秒）。每轮现读，改了立即生效。
     *  默认值必须与宿主侧 BridgeServer.DEFAULT_SYNC_HEARTBEAT_SEC 一致（hook 进程独立取包，不引用宿主类）。 */

    // ======================= 第 1 层：本地只读查询（历史 / 群成员） =======================

    /**
 * 按 msgId 取消息对象：和 NetSceneSendMsg.doScene 同一条路，v8(MAX) 拿所有待发行再按 msgId 找。 别用 U1(talker,msgId)——实测它返回的是 Integer，不是消息。
 */

    /** 群聊拍一拍 record 里没有 talker，用 DbTalker 缓存反查；私聊直接就是对方 wxid。 */
    /**
 * 判断这次拍一拍发生在哪个会话。 以前的写法是「在最近 5 个群里找同时包含你和拍你的人」，只要你们同群就判成群拍—— 结果**私聊拍的也会被回拍到群里**。
 */

    /**
 * 微信 rconversation.conversationTime 的单位随版本不同： 实测 8.0.79 是**微秒**（1795930361964000），老库可能是秒或毫秒。 之前一律按秒乘 1000，导致时间窗口判断永远失败，群拍全靠 capture 兜着。
 */

    /** 群会话时间是否紧挨着这次拍；抽成纯函数便于单测。 */

    /** 只比对成员列表；不要再用 displayname，那条件恒真，等于没校验。 */
    /**
 * mars 长连接保活。微信退后台时会调 j1.Y(false) → MMStnManager.switchProcessActiveState(false)， mars 据此把长连接降级、延后推送与任务，所以进程没冻、TCP 显示 ESTAB，拍一拍也要等回前台才处理。
 */
}
