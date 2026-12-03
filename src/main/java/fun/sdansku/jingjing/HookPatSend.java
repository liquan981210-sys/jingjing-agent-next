package fun.sdansku.jingjing;

import android.os.SystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 回拍一拍：走微信内部接口发「拍一拍」，含随机判定与防连拍保护。
 *
 * 从 {@link WechatHook} 拆出来是因为它自成一条动作链路（判定 → 构造 → 发送 → 记录），
 * 与消息投递、消息捕获都不交叉；拆开后调回拍策略只需动这里。
 * 防连拍是必要保护：同一会话短时间内重复回拍会被对方当成骚扰。
 */
final class HookPatSend {
    /** 工具类不创建实例。 */
    private HookPatSend() {}

    static void sendPatNow(final String talker,final String user){
        sendPatNow(talker,user,false);
    }

    static void sendPatNow(final String talker,final String user,final boolean manual){
        if(!HookState.PAT_BACK_REAL){
            XposedBridge.log("鲸鲸: 回拍已停用(现有通道服务器不认) user="+user);
            return;
        }
        try{
            final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
            final Throwable[] err=new Throwable[1];
            HookState.main.post(()->{
                try{
                    final String target=(user==null||user.isEmpty())?talker:user;
                    if(!manual&&HookState.patBackChance<100){
                        int roll=HookState.patBackRoll.nextInt(100);
                        if(roll>=HookState.patBackChance){
                            XposedBridge.log("鲸鲸: 回拍按概率跳过 chance="+HookState.patBackChance+"% roll="+roll);
                            return;
                        }
                    }
                    long nowMs=System.currentTimeMillis();
                    synchronized(HookState.patBackAt){
                        Long last=HookState.patBackAt.get(talker+"|"+target);
                        long window=manual?20000L:2500L;
                        if(last!=null&&nowMs-last<window){
                            XposedBridge.log("鲸鲸: 回拍跳过("+(manual?"已自动回过":"同人护栏")+") user="+target
                                    +" since="+(nowMs-last)+"ms");
                            return;
                        }
                        HookState.patBackAt.put(talker+"|"+target,nowMs);
                        if(HookState.patBackAt.size()>64)HookState.patBackAt.clear();
                    }
                    if(sendPatByHandler(talker,target))return;
                    sendPatManual(talker,target);
                }catch(Throwable t){err[0]=t;}
                finally{latch.countDown();}
            });
            latch.await(5,TimeUnit.SECONDS);
            if(err[0]!=null)throw err[0];
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 回拍失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }
    }

    static boolean sendPatByHandler(String talker,String target){
        try{
            Class<?> jCls=XposedHelpers.findClass("nw3.j",HookState.loader);
            Class<?> lIface=XposedHelpers.findClass("kw3.l",HookState.loader);
            Object handler=XposedHelpers.newInstance(jCls);
            Object proxy=java.lang.reflect.Proxy.newProxyInstance(HookState.loader,new Class<?>[]{lIface},
                    (p0,method,args)->{
                        String n=method.getName();
                        if("getTagUsername".equals(n))return target;
                        if("getTagTalker".equals(n))return talker;
                        if("getTagScene".equals(n))return Integer.valueOf(0);
                        Class<?> rt=method.getReturnType();
                        if(rt==boolean.class)return Boolean.FALSE;
                        if(rt==int.class)return Integer.valueOf(0);
                        if(rt==long.class)return Long.valueOf(0L);
                        return null;
                    });
            XposedHelpers.setObjectField(handler,"a",proxy);
            XposedHelpers.callMethod(handler,"d");
            HookState.patBackGuardUntil=SystemClock.elapsedRealtime()+1500;
            XposedBridge.log("鲸鲸: 回拍已提交(微信 PatHandler) talker="+talker+" user="+target);
            return true;
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: PatHandler 回拍不可用 "+t.getClass().getSimpleName()+" "+t.getMessage());
            return false;
        }
    }

    static void sendPatManual(String talker,String target){
        try{
            Class<?> lCls=XposedHelpers.findClass("jw3.l",HookState.loader);
            Object ext=XposedHelpers.callStaticMethod(XposedHelpers.findClass("ni5.n0",HookState.loader),"c",lCls);
            if(ext==null)throw new NullPointerException("pat ext null");
            Boolean can=(Boolean)XposedHelpers.callMethod(ext,"yj",0,talker,target);
            if(can==null||!can){
                XposedBridge.log("鲸鲸: 回拍拒绝(微信不允许拍) talker="+talker+" user="+target);
                return;
            }
            String self=HookSelf.selfWxid();
            String suffix=(String)XposedHelpers.callMethod(ext,"Jj",target,talker);
            int nowSec=(int)(System.currentTimeMillis()/1000);
            Object pair=XposedHelpers.callMethod(ext,"Kj",talker,self,target,suffix,nowSec,0L);
            long msgId=-1;
            if(pair!=null){
                Object first=XposedHelpers.getObjectField(pair,"first");
                if(first instanceof Long)msgId=(Long)first;
            }
            XposedBridge.log("鲸鲸: 回拍本地记录(手工) msgId="+msgId+" talker="+talker+" user="+target);
            if(msgId<=0){
                XposedBridge.log("鲸鲸: 回拍失败(本地记录未生成)");
                return;
            }
            Class<?> bCls=XposedHelpers.findClass("mw3.b",HookState.loader);
            Object scene=XposedHelpers.newInstance(bCls,pair,talker,target,1);
            Object dispatcher=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"e");
            Object r=XposedHelpers.callMethod(dispatcher,"g",scene);
            // 复刻 nw3.j.d 的后半段：设置 jw3.l.e = mw3.c，并向 jw3.l.f 注册 handler 291 超时回滚
            try{
                Class<?> cCls=XposedHelpers.findClass("mw3.c",HookState.loader);
                Object cObj=XposedHelpers.newInstance(cCls);
                XposedHelpers.setObjectField(cObj,"b",Integer.valueOf(0));
                XposedHelpers.setObjectField(cObj,"c",talker);
                XposedHelpers.setObjectField(cObj,"d",target);
                XposedHelpers.setObjectField(cObj,"e",pair);
                XposedHelpers.setObjectField(ext,"e",cObj);
                Object handler=XposedHelpers.getObjectField(ext,"f");
                int timeout=XposedHelpers.getStaticIntField(lCls,"i");
                android.os.Message m=(android.os.Message)XposedHelpers.callMethod(handler,"obtainMessage",
                        Integer.valueOf(291),cObj);
                XposedHelpers.callMethod(handler,"sendMessageDelayed",m,Long.valueOf((long)timeout));
                XposedBridge.log("鲸鲸: 回拍已注册超时回滚 timeout="+timeout+"ms");
            }catch(Throwable t2){
                XposedBridge.log("鲸鲸: 回拍回滚注册失败 "+t2.getClass().getSimpleName()+" "+t2.getMessage());
            }
            HookState.patBackGuardUntil=SystemClock.elapsedRealtime()+1500;
            XposedBridge.log("鲸鲸: 回拍已发送(手工) sendpat msgId="+msgId+" dispatched="+r);
            HookSender.watchSendStatus(msgId,"回拍");
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 手工回拍失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }
    }
}
