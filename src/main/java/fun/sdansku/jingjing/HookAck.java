package fun.sdansku.jingjing;

import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 发送确认与重试：发出去之后核对服务端回执、拼接重试参数、把消息入库。
 *
 * 从 {@link WechatHook} 拆出来是因为这些是彼此独立的小工具，留在钩子类里只会挤占篇幅；
 * 每个方法都只做一件事，调用方按需取用。
 */
final class HookAck {
    /** 工具类不创建实例。 */
    private HookAck() {}

    static boolean sendWithRetry(final String tag,final WechatHook.SendAction action,final long[] outId){
        return sendWithRetry(tag,action,outId,null);
    }

    static boolean sendWithRetry(final String tag,final WechatHook.SendAction action,final long[] outId,final WechatHook.SendDone done){
        long id=0L;
        Throwable first=null;
        try{
            id=action.run();
        }catch(Throwable t){
            first=t;
            XposedBridge.log("鲸鲸: 发送失败("+tag+") "+t.getClass().getSimpleName()+" "+t.getMessage());
        }
        if(first!=null){
            HookState.main.postDelayed(()->HookState.sendJobs.execute(()->HookSender.retrySend(tag,action,outId,done)),600L);
            return false;   // 重试还没跑，最终结果由 retrySend/done 收尾
        }
        if(outId!=null&&outId.length>0)outId[0]=id;
        if(id>0){HookState.lastLocalSendAt=System.currentTimeMillis();HookSender.watchSendStatus(id,tag);}
        if(done!=null)done.done(true,id);
        return true;
    }

    static long latestSentTextMsgIdAfter(String talker,long before){
        Object db=HookState.wechatDb; if(db==null)return 0L;
        for(int i=0;i<6;i++){
            android.database.Cursor c=null;
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT msgId FROM message WHERE talker=? AND isSend=1 AND type=1 AND msgId>? ORDER BY msgId DESC LIMIT 1",
                        new String[]{talker,String.valueOf(before)});
                if(c!=null&&c.moveToFirst()&&c.getLong(0)>before)return c.getLong(0);
            }catch(Throwable t){}
            finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            try{Thread.sleep(80L);}catch(InterruptedException ignored){break;}
        }
        return 0L;
    }

    static long maxSentTextMsgId(String talker){
        Object db=HookState.wechatDb; if(db==null)return 0L;
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT MAX(msgId) FROM message WHERE talker=? AND isSend=1 AND type=1",new String[]{talker});
            return (c!=null&&c.moveToFirst())?c.getLong(0):0L;
        }catch(Throwable t){return 0L;}
        finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
    }

    static Object findPendingMsg(Object store,long msgId) throws Exception{
        java.util.List<?> pending=(java.util.List<?>)XposedHelpers.callMethod(store,"v8",Integer.MAX_VALUE);
        if(pending!=null)for(Object o:pending){
            try{
                if(XposedHelpers.getLongField(o,"field_msgId")==msgId)return o;
            }catch(Throwable ignored){}
        }
        return null;
    }

    static void sendAck(String id,boolean queued,String state){
        XposedBridge.log("鲸鲸: sendAck id="+id+" queued="+queued+" state="+state);
        try{
            JSONObject ack=new JSONObject();
            ack.put("t","sent").put("id",id).put("state",state).put("queued",queued);
            HookState.net.send(ack.toString());
        }catch(Exception ignored){}
    }

    static void captureDb(Object f9,Object[] args){
        if(HookState.wechatDb!=null)return;
        try{
            if(f9!=null){
                Object db=XposedHelpers.getObjectField(f9,"r");
                if(db!=null){HookState.wechatDb=db;XposedBridge.log("鲸鲸: 已捕获微信 DB 句柄");return;}
            }
        }catch(Throwable ignored){}
        if(args!=null&&args.length>0&&args[0]!=null){
            HookState.wechatDb=args[0];
            XposedBridge.log("鲸鲸: 已捕获微信 DB 构造参数");
        }
    }
}
