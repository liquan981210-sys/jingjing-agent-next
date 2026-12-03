package fun.sdansku.jingjing;

import android.content.Context;

import java.util.ArrayList;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;

/**
 * 保活链路：让微信进程在后台不被回收，并维持长连接心跳。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块只在进程生命周期上做文章（挂 MARS 心跳、
 * 推进前台状态、启动拍一拍轮询），与消息收发无关；拆开后调保活策略只动这里。
 * 保活会额外耗电，因此全部受开关控制，关掉即不再挂任何钩子。
 */
final class HookKeepAlive {
    /** 工具类不创建实例。 */
    private HookKeepAlive() {}

    static void advanceLifecycleToResumed(Object lifecycle){
        try{
            Class<?> stateCls=XposedHelpers.findClass("androidx.lifecycle.n",HookState.loader);
            Class<?> evtCls=XposedHelpers.findClass("androidx.lifecycle.m",HookState.loader);
            Class<?> obsCls=XposedHelpers.findClass("androidx.lifecycle.v",HookState.loader);
            Object resumed=XposedHelpers.getStaticObjectField(stateCls,"RESUMED");
            Object onStart=XposedHelpers.getStaticObjectField(evtCls,"ON_START");
            Object onResume=XposedHelpers.getStaticObjectField(evtCls,"ON_RESUME");
            Object owner=XposedHelpers.getObjectField(lifecycle,"b");
            Map<?,?> observers=(Map<?,?>)XposedHelpers.getObjectField(lifecycle,"d");
            XposedHelpers.setObjectField(lifecycle,"c",resumed);
            if(observers!=null&&owner!=null){
                for(Object obs:new ArrayList<>(observers.values())){
                    if(obsCls.isInstance(obs)){
                        try{
                            XposedHelpers.callMethod(obs,"onStateChanged",owner,onStart);
                            XposedHelpers.callMethod(obs,"onStateChanged",owner,onResume);
                        }catch(Throwable ignored){}
                    }
                }
            }
        }catch(Throwable ignored){}
    }

    static void startPatPoll(){
        if(HookState.patPollStarted)return;
        HookState.patPollStarted=true;
        Thread t=new Thread(()->{
            while(true){
                try{
                    Thread.sleep(3000);
                    if(HookState.wechatDb==null||!HookState.patOn)continue;
                    HookPat.pollPatOnce();
                }catch(Throwable ignored){
                }
            }
        },"jingjing-pat-poll");
        t.setDaemon(true);
        t.start();
        XposedBridge.log("鲸鲸: 拍一拍轮询已启动");
        scheduleKeepAlive(3000);
    }

    static void scheduleKeepAlive(long delayMs){
        if(!HookState.keepAliveOn||HookState.keepAliveStarted)return;
        HookState.main.postDelayed(()->{
            if(!HookState.keepAliveOn||HookState.keepAliveStarted)return;
            try{
                Class<?> svcCls=XposedHelpers.findClass(
                        "com.tencent.mm.plugin.backup.migration.MigrationForegroundService",HookState.loader);
                if(!HookState.keepAliveHooked){
                    XposedBridge.hookAllMethods(svcCls,"onCreate",new XC_MethodHook(){
                        @Override protected void beforeHookedMethod(MethodHookParam param){param.setResult(null);}
                    });
                    XposedBridge.hookAllMethods(svcCls,"onBind",new XC_MethodHook(){
                        @Override protected void beforeHookedMethod(MethodHookParam param){param.setResult(null);}
                    });
                    XposedBridge.hookAllMethods(svcCls,"onDestroy",new XC_MethodHook(){
                        @Override protected void beforeHookedMethod(MethodHookParam param){param.setResult(null);}
                    });
                    XposedBridge.hookAllMethods(svcCls,"onStartCommand",new XC_MethodHook(){
                        @Override protected void beforeHookedMethod(MethodHookParam param){
                            keepAliveForeground((android.app.Service)param.thisObject);
                            param.setResult(1); // START_STICKY
                        }
                    });
                    HookState.keepAliveHooked=true;
                }
                android.content.Intent i=new android.content.Intent(HookState.context,svcCls);
                HookState.context.startForegroundService(i);
                HookState.keepAliveStarted=true;
                XposedBridge.log("鲸鲸: 保活前台服务已请求 MigrationForegroundService");
                installMarsKeepActive();
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 保活启动失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
                scheduleKeepAlive(15000);
            }
        },delayMs);
    }

    static void installMarsKeepActive(boolean syncHeartbeat){
        if(HookState.marsKeepInstalled)return;
        try{
            final Class<?> mmStn=HookState.loader.loadClass("com.tencent.mars.mm.MMStnManager");
            XposedBridge.hookAllMethods(mmStn,"switchProcessActiveState",new XC_MethodHook(){
                @Override protected void beforeHookedMethod(MethodHookParam param){
                    if(param.args!=null&&param.args.length>0&&Boolean.FALSE.equals(param.args[0])){
                        param.args[0]=Boolean.TRUE;
                        XposedBridge.log("鲸鲸: mars switchProcessActiveState(false) 已改写为 true");
                    }
                }
            });
            if(syncHeartbeat){
                final Class<?> syncCls=HookState.loader.loadClass("f61.a1");
                final Class<?> dispatcherCls=HookState.loader.loadClass("pp0.i1");
                Thread t=new Thread(()->{
                    int n=0;
                    while(true){
                        try{
                            // 间隔可配：微信在后台、会话免打扰时，自己不会急着拉消息，
                            // 全靠这个心跳把新消息拽过来。原来写死 60s，观感就是「半天不回」。
                            long interval=syncIntervalMs();
                            // 刚回完话的 10 秒内适度提速到 4 秒（10 次/20 秒太频繁了）
                            if(System.currentTimeMillis()-HookState.lastLocalSendAt<10_000L
                                    && HookState.net.connected && interval>4000L) interval=4000L;
                            Thread.sleep(interval);
                            n++;
                            Object sync=XposedHelpers.newInstance(syncCls,0);
                            Object dispatcher=XposedHelpers.callStaticMethod(dispatcherCls,"e");
                            Object r=XposedHelpers.callMethod(dispatcher,"g",sync);
                            if(n%30==1)HLog.d("SYNC","n="+n+" dispatched="+r+" pid="+android.os.Process.myPid());
                        }catch(Throwable e){
                            if(n%30==1)HLog.w("SYNC",e.getClass().getSimpleName()+" "+e.getMessage());
                        }
                    }
                },"jingjing-newsync");
                t.setDaemon(true);
                t.start();
            }
            HookState.marsKeepInstalled=true;
            XposedBridge.log("鲸鲸: mars 活跃态已锁定 + newsync 心跳="
                    +(syncHeartbeat?(syncIntervalMs()/1000L)+"s":"off")+" pid="+android.os.Process.myPid());
        }catch(Throwable e){
            XposedBridge.log("鲸鲸: mars 活跃态锁定失败 "+e.getClass().getSimpleName()+" "+e.getMessage());
        }
    }

    static long syncIntervalMs(){
        try{
            int sec=HookState.context.getSharedPreferences("agent_config",Context.MODE_PRIVATE)
                    .getInt("wechat_sync_heartbeat_sec",HookState.SYNC_HEARTBEAT_DEFAULT_SEC);
            if(sec<3)sec=3;
            if(sec>120)sec=120;
            return sec*1000L;
        }catch(Throwable t){
            return HookState.SYNC_HEARTBEAT_DEFAULT_SEC*1000L;
        }
    }

    static void stopKeepAlive(){
        if(!HookState.keepAliveStarted)return;
        try{
            Class<?> svcCls=XposedHelpers.findClass(
                    "com.tencent.mm.plugin.backup.migration.MigrationForegroundService",HookState.loader);
            HookState.context.stopService(new android.content.Intent(HookState.context,svcCls));
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 保活停止失败 "+t.getClass().getSimpleName());
        }
        HookState.keepAliveStarted=false;
        XposedBridge.log("鲸鲸: 保活前台服务已停止");
    }

    static void keepAliveForeground(android.app.Service svc){
        try{
            final String cid="jingjing_keep_alive";
            android.app.NotificationManager nm=(android.app.NotificationManager)
                    HookState.context.getSystemService(Context.NOTIFICATION_SERVICE);
            if(nm!=null&&android.os.Build.VERSION.SDK_INT>=26){
                android.app.NotificationChannel ch=new android.app.NotificationChannel(
                        cid,"鲸鲸保活",android.app.NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            android.app.Notification n=new android.app.Notification.Builder(HookState.context,cid)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("鲸鲸保活")
                    .setContentText("微信保持前台运行")
                    .setOngoing(true)
                    .setPriority(android.app.Notification.PRIORITY_MIN)
                    .build();
            svc.startForeground(7301,n,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            XposedBridge.log("鲸鲸: 保活前台通知已挂起");
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 保活前台通知失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }
    }

    static void installMarsKeepActive(){
        installMarsKeepActive(true);
    }
}
