package fun.sdansku.jingjing;

import android.os.Looper;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 发送链路：主线程排队、失败重试、投递后跟踪状态、按消息插入数据库记录、拼引用回复的 XML。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块是「把一条消息真正发出去」的全过程，
 * 失败重试与状态跟踪自成一套；拆开后改发送策略只需动这里。
 * 所有发送都要先排队到主线程——微信的发送接口不是线程安全的。
 */
final class HookSender {
    /** 工具类不创建实例。 */
    private HookSender() {}

    /**
     * 只把「最终入队」这一下丢回微信主线程：queue.g(scene) 是微信自己的发送入口，必须在主线程调。
     * 建 scene、写库（insertAppMsg）、查库一律留在调用方的后台线程，
     * 主线程既不做 DB 也不等 sleep——之前这些全塞在 main.post 里，主线程卡住就是 ANR。
     */
    static boolean queueOnMain(final Object scene) throws Throwable{
        if(scene==null)return false;
        if(Looper.myLooper()==Looper.getMainLooper()){
            Object queue=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"e");
            return Boolean.TRUE.equals(XposedHelpers.callMethod(queue,"g",scene));
        }
        final boolean[] ok={false};
        final Throwable[] err=new Throwable[1];
        final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
        HookState.main.post(()->{
            try{
                Object queue=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"e");
                ok[0]=Boolean.TRUE.equals(XposedHelpers.callMethod(queue,"g",scene));
            }catch(Throwable t){err[0]=t;}
            finally{latch.countDown();}
        });
        try{latch.await(8,TimeUnit.SECONDS);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}
        if(err[0]!=null)throw err[0];
        return ok[0];
    }

    /** sendWithRetry 的 600ms 后二次排队部分：在后台线程跑一次重试，并统一收尾。 */
    static void retrySend(String tag,WechatHook.SendAction action,long[] outId,WechatHook.SendDone done){
        long id=0L;
        try{
            id=action.run();
            XposedBridge.log("鲸鲸: 发送重试成功("+tag+") msgId="+id);
        }catch(Throwable t2){
            XposedBridge.log("鲸鲸: 发送重试仍失败("+tag+") "+t2.getClass().getSimpleName()+" "+t2.getMessage());
            if(done!=null)done.done(false,0L);
            return;
        }
        if(outId!=null&&outId.length>0)outId[0]=id;
        if(id>0){HookState.lastLocalSendAt=System.currentTimeMillis();HookSender.watchSendStatus(id,tag);}
        if(done!=null)done.done(true,id);
    }

    /** 发出 20 秒后回查 message.status：1=发送中(卡住) 2=成功 3=失败。只打一行，避免刷屏。 */
    static void watchSendStatus(final long msgId,final String tag){
        if(msgId<=0)return;
        // 20 秒计时交给主线程 loop（postDelayed 只做个闹钟），真正的查库丢到后台执行器：
        // 以前查库本身也在主线程跑，微信主线程一卡就是几百毫秒。
        HookState.main.postDelayed(()->HookState.sendJobs.execute(()->{
            android.database.Cursor c=null;
            try{
                Object db=HookState.wechatDb;
                if(db==null)return;
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT status,msgSvrId FROM message WHERE msgId="+msgId+" LIMIT 1",new String[0]);
                int st=-1;long svr=0;
                if(c!=null&&c.moveToNext()){st=c.getInt(0);svr=c.getLong(1);}
                XposedBridge.log("鲸鲸: "+tag+" 送达 status="+st+" msgSvrId="+svr+" msgId="+msgId
                        +"(svrId>0 才算服务器真的收下)");
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: "+tag+" 状态查询失败 "+t.getClass().getSimpleName());
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        }),20000L);
    }

    /** 把引用消息插入微信 message 表（type=49, isSend=1），返回本地 msgId 供 sendappmsg 使用。 */
    static long insertAppMsg(String talker,String xml){
        try{
            Class<?> e9Cls=XposedHelpers.findClass("com.tencent.mm.storage.e9",HookState.loader);
            Object m=XposedHelpers.newInstance(e9Cls);
            XposedHelpers.callMethod(m,"s1",Integer.valueOf(1));
            XposedHelpers.callMethod(m,"t1",talker);
            XposedHelpers.callMethod(m,"a1",Long.valueOf(System.currentTimeMillis()));
            XposedHelpers.callMethod(m,"i1",Integer.valueOf(1));
            XposedHelpers.callMethod(m,"Z0",xml);
            XposedHelpers.callMethod(m,"setType",Integer.valueOf(49));
            Object acc=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"v",
                    XposedHelpers.findClass("po3.c4",HookState.loader));
            Object store=XposedHelpers.callMethod(acc,"Ij");
            Object id=XposedHelpers.callMethod(store,"Mb",m);
            return id instanceof Long?(Long)id:-1L;
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: insertAppMsg 失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
            return -1L;
        }
    }

    /**
     * 构造 type=57 引用消息 XML（模板取自微信自己发的引用消息）。
     * 引用对象是触发这次回复的那条消息：15 分钟内有效，否则退回普通文本。
     */
    static String buildQuoteXml(String id,String talker,String reply){
        try{
            String raw=null;
            if(id!=null&&!id.isEmpty()){
                synchronized(HookState.lastTriggerById){raw=HookState.lastTriggerById.remove(id);}
            }
            if(raw==null){
                synchronized(HookState.lastTrigger){raw=HookState.lastTrigger.get(talker);}
            }
            if(raw==null)return null;
            JSONObject t=new JSONObject(raw);
            if(System.currentTimeMillis()-t.optLong("at",0)>15*60_000L)return null;
            String from=t.optString("from","");
            String svr=t.optString("svr","0");
            String content=t.optString("content","");
            String name=HookQuery.contactName(t.optString("name",from));
            long ct=t.optLong("ct",System.currentTimeMillis()/1000L);
            String self=HookSelf.selfWxid();
            String fromUsr=talker.endsWith("@chatroom")?talker:from;
            if(!self.isEmpty()&&from.equals(self))return null;
            StringBuilder b=new StringBuilder(512);
            b.append("<?xml version=\"1.0\"?>\n<msg><appmsg>");
            b.append("<title>").append(HookQuery.xmlEsc(reply)).append("</title>");
            b.append("<action>view</action><type>57</type>");
            b.append("<refermsg><type>1</type>");
            b.append("<svrid>").append(HookQuery.xmlEsc(svr)).append("</svrid>");
            b.append("<fromusr>").append(HookQuery.xmlEsc(fromUsr)).append("</fromusr>");
            b.append("<chatusr>").append(HookQuery.xmlEsc(from)).append("</chatusr>");
            b.append("<displayname>").append(HookQuery.xmlEsc(name)).append("</displayname>");
            b.append("<content>").append(HookQuery.xmlEsc(content)).append("</content>");
            b.append("<createtime>").append(ct).append("</createtime>");
            b.append("</refermsg><appattach/></appmsg>");
            b.append("<fromusername>").append(HookQuery.xmlEsc(self)).append("</fromusername>");
            b.append("<scene>0</scene><appinfo><version>1</version><appname/></appinfo>");
            b.append("<commenturl/></msg>");
            return b.toString();
        }catch(Throwable t){
            return null;
        }
    }
}
