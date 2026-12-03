package fun.sdansku.jingjing;

import java.lang.reflect.Method;
import java.util.Arrays;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Xposed 钩子注册：把需要拦截的微信方法逐个挂上回调。
 *
 * 从 {@link WechatHook} 拆出来是因为这里只做「挂哪几个点、挂完做什么」，
 * 是整条链路的入口清单；单独成类后要核对拦截面只需读这一个文件。
 * 每个钩子都按类名 + 方法名精确匹配，找不到就跳过——微信版本会变，不能要求全命中。
 */
final class HookInstall {
    /** 工具类不创建实例。 */
    private HookInstall() {}

    static void install(){
        Class<?> msg=XposedHelpers.findClassIfExists("com.tencent.mm.storage.e9",HookState.loader);if(msg==null)return;
        for(String name:new String[]{"l41.aa","b41.aa","l41.ba","b41.ba","com.tencent.mm.storage.f9"}){
            Class<?> cls=XposedHelpers.findClassIfExists(name,HookState.loader);if(cls==null)continue;
            final boolean isF9="com.tencent.mm.storage.f9".equals(name);
            if(isF9){
                try{XposedBridge.hookAllConstructors(cls,new XC_MethodHook(){
                    @Override protected void afterHookedMethod(MethodHookParam p){HookAck.captureDb(p.thisObject,p.args);}
                });}catch(Throwable ignored){}
            }
            for(Method method:cls.getDeclaredMethods()){
                String n=method.getName();
                if(!(n.equals("n")||n.equals("o")||Arrays.asList("U8","W8","na","ta","Mb","Nb","Sb","Tb","pa","Hc").contains(n)))continue;
                Class<?>[] ps=method.getParameterTypes();boolean match=false;
                for(Class<?> type:ps)if(type==msg)match=true;
                if(!match||ps.length>4)continue;
                try{XposedBridge.hookMethod(method,new XC_MethodHook(){
                    @Override protected void afterHookedMethod(MethodHookParam p){if(p.hasThrowable())return;if(isF9&&HookState.wechatDb==null)HookAck.captureDb(p.thisObject,null);for(Object a:p.args)if(msg.isInstance(a))HookCapture.capture(a);}
                });HookState.hooked.add(method);}catch(Throwable ignored){}
            }
        }
        try{
            Class<?> sp0Cls=XposedHelpers.findClassIfExists("sp0.s",HookState.loader);
            Class<?> obsCls=XposedHelpers.findClassIfExists("androidx.lifecycle.x",HookState.loader);
            if(sp0Cls!=null&&obsCls!=null){
                XposedHelpers.findAndHookMethod(sp0Cls,"a",obsCls,new XC_MethodHook(){
                    @Override protected void afterHookedMethod(MethodHookParam param){
                        Object lc=param.thisObject,obs=param.args==null||param.args.length==0?null:param.args[0];
                        if(lc==null||obs==null)return;
                        try{
                            Class<?> evObs=XposedHelpers.findClassIfExists("androidx.lifecycle.v",HookState.loader);
                            if(evObs!=null&&evObs.isInstance(obs)){
                                Class<?> evCls=XposedHelpers.findClass("androidx.lifecycle.m",HookState.loader);
                                Object owner=XposedHelpers.getObjectField(lc,"b");
                                Object onStart=XposedHelpers.getStaticObjectField(evCls,"ON_START");
                                Object onResume=XposedHelpers.getStaticObjectField(evCls,"ON_RESUME");
                                XposedHelpers.callMethod(obs,"onStateChanged",owner,onStart);
                                XposedHelpers.callMethod(obs,"onStateChanged",owner,onResume);
                            }
                        }catch(Throwable ignored){}
                    }
                });
            }
        }catch(Throwable ignored){}
        try{
            Class<?> i0Cls=XposedHelpers.findClassIfExists("rt5.i0",HookState.loader);
            Class<?> contCls=XposedHelpers.findClassIfExists("kotlin.coroutines.Continuation",HookState.loader);
            if(i0Cls!=null&&contCls!=null){
                XposedHelpers.findAndHookMethod(i0Cls,"emit",Object.class,contCls,new XC_MethodHook(){
                    @Override protected void beforeHookedMethod(MethodHookParam param){
                        Object hObj=param.args==null||param.args.length==0?null:param.args[0];
                        if(hObj!=null){
                            Object rt=null;long lid=0;
                            try{rt=XposedHelpers.getObjectField(hObj,"a");lid=XposedHelpers.getLongField(hObj,"c");}catch(Throwable ignored){}
                            XposedBridge.log("鲸鲸: 发图状态 "+rt+" localId="+lid);
                        }
                    }
                });
            }
        }catch(Throwable ignored){}
        // 群聊拍一拍不走消息插入路径，单独 hook patMsg 处理器 qp5.i1.x(...)
        try{
            Class<?> patCls=XposedHelpers.findClassIfExists("qp5.i1",HookState.loader);
            Class<?> ro3Cls=XposedHelpers.findClassIfExists("ro3.l0",HookState.loader);
            Class<?> msgCls=XposedHelpers.findClassIfExists("com.tencent.mm.storage.e9",HookState.loader);
            // 回拍（sendpat）的回包：判断到底有没有被服务端接受
            try{
                Class<?> sendPatCls=XposedHelpers.findClassIfExists("mw3.b",HookState.loader);
                if(sendPatCls!=null){
                    XposedBridge.hookAllMethods(sendPatCls,"onGYNetEnd",new XC_MethodHook(){
                        @Override protected void afterHookedMethod(MethodHookParam param){
                            try{
                                Object et=param.args[0],ec=param.args[1];
                                Object msg=param.args.length>2?param.args[2]:"";
                                XposedBridge.log("鲸鲸: 回拍回包 errType="+et+" errCode="+ec);
                                java.util.concurrent.CountDownLatch l=HookState.patAckLatch;
                                if(l!=null)l.countDown();
                            }catch(Throwable ignored){}
                        }
                    });
                    XposedBridge.log("鲸鲸: 回拍回包已挂载 mw3.b");
                }
            }catch(Throwable ignored){}
            if(patCls!=null&&msgCls!=null){
                for(Method m:patCls.getDeclaredMethods()){
                    if(!"x".equals(m.getName()))continue;
                    Class<?>[] ps=m.getParameterTypes();
                    if(ps.length!=4||ps[2]!=msgCls)continue;
                    try{
                        XposedBridge.hookMethod(m,new XC_MethodHook(){
                            @Override protected void afterHookedMethod(MethodHookParam param){
                                try{
                                    if(param.args==null||param.args.length<3)return;
                                    Object msg=param.args[2];
                                    if(msgCls.isInstance(msg))HookCapture.capture(msg);
                                }catch(Throwable ignored){}
                            }
                        });
                        HookState.hooked.add(m);
                        XposedBridge.log("鲸鲸: 拍一拍处理器已挂载 qp5.i1.x");
                    }catch(Throwable ignored){}
                }
            }
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 拍一拍处理器挂载失败 "+t.getClass().getSimpleName());
        }
        // 拍一拍最终记录方法 jw3.r.yj(long, nd5.af5)：私聊/群聊都会走这里
        try{
            Class<?> rCls=XposedHelpers.findClassIfExists("jw3.r",HookState.loader);
            Class<?> af5Cls=XposedHelpers.findClassIfExists("nd5.af5",HookState.loader);
            if(rCls!=null&&af5Cls!=null){
                for(Method m:rCls.getDeclaredMethods()){
                    if(!"yj".equals(m.getName()))continue;
                    Class<?>[] ps=m.getParameterTypes();
                    if(ps.length!=2||ps[0]!=long.class||ps[1]!=af5Cls)continue;
                    try{
                        XposedBridge.hookMethod(m,new XC_MethodHook(){
                            @Override protected void afterHookedMethod(MethodHookParam param){
                                try{
                                    Object rec=param.args[1];
                                    if(rec==null)return;
                                    String from=HookXml.safeField(rec,"d");
                                    String patted=HookXml.safeField(rec,"e");
                                    String tpl=HookXml.safeField(rec,"f");
                                    Object svrObj=XposedHelpers.getObjectField(rec,"i");
                                    String svr=svrObj==null?"0":String.valueOf(svrObj);
                                    HookPat.onPatRecord(from,patted,tpl,svr);
                                }catch(Throwable t){
                                    XposedBridge.log("鲸鲸: PAT_REC 处理异常 "+t.getClass().getSimpleName());
                                }
                            }
                        });
                        HookState.hooked.add(m);
                        XposedBridge.log("鲸鲸: 拍一拍记录方法已挂载 jw3.r.yj");
                    }catch(Throwable ignored){}
                }
            }
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 拍一拍记录挂载失败 "+t.getClass().getSimpleName());
        }
        XposedBridge.log("鲸鲸: 消息方法挂载数量 "+HookState.hooked.size());
    }

}
