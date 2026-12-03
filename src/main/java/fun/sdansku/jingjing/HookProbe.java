package fun.sdansku.jingjing;

import org.json.JSONObject;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 诊断探测：把微信当前的关键状态整理成 JSON 回给桥，供设置页排查。
 *
 * 从 {@link WechatHook} 拆出来是因为它只读不写——读库、拼 JSON、经桥发回，
 * 不改任何钩子状态；出问题时先看这里的输出。
 */
final class HookProbe {
    /** 工具类不创建实例。 */
    private HookProbe() {}

    /** 诊断：把库里最近几条带 atuserlist 的消息打出来（content + msgsource），作为原生 @ 的格式模板。 */
    static void probeAt(){
        Object db=HookState.wechatDb;
        if(db==null){XposedBridge.log("鲸鲸: at_probe 无 DB 句柄");return;}
        android.database.Cursor pc=null;
        try{
            pc=(android.database.Cursor)XposedHelpers.callMethod(db,"t","PRAGMA table_info(message)",new String[0]);
            StringBuilder cols=new StringBuilder();
            while(pc!=null&&pc.moveToNext())cols.append(pc.getString(1)).append(',');
            XposedBridge.log("鲸鲸: at_probe columns="+cols);
        }catch(Throwable t){XposedBridge.log("鲸鲸: at_probe columns 失败 "+t.getClass().getSimpleName());}
        finally{if(pc!=null)try{pc.close();}catch(Throwable ignored){}}
        for(String col:new String[]{"reserved","lvbuffer"}){
            android.database.Cursor mc=null;
            try{
                mc=(android.database.Cursor)XposedHelpers.callMethod(db,"t","SELECT typeof("+col+"),"+col+" FROM message WHERE msgId=1778",new String[0]);
                if(mc!=null&&mc.moveToFirst()){
                    String v;
                    if(mc.getType(1)==android.database.Cursor.FIELD_TYPE_BLOB){
                        byte[] b=mc.getBlob(1);
                        StringBuilder sb=new StringBuilder();
                        for(int i=0;i<b.length&&i<500;i++){int x=b[i]&0xff;sb.append(x<32||x>126?String.format("<%02X>",x):(char)x);}
                        v="blob["+b.length+"] "+sb;
                    }else v=mc.getString(1);
                    XposedBridge.log("鲸鲸: at_probe "+col+" type="+mc.getString(0)+" = "+v);
                }
                else XposedBridge.log("鲸鲸: at_probe "+col+" 查不到");
            }catch(Throwable t){XposedBridge.log("鲸鲸: at_probe "+col+" 失败 "+t.getClass().getSimpleName());}
            finally{if(mc!=null)try{mc.close();}catch(Throwable ignored){}}
        }
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT type,status,isSend,talker,content,msgSvrId,createTime,msgId FROM message WHERE talker='"+HookSelf.selfWxid()+"' AND isSend=1 ORDER BY msgId DESC LIMIT 4",
                    new String[0]);
            int n=0;
            if(c==null)XposedBridge.log("鲸鲸: at_probe cursor 为 null（SQL 可能有问题）");
            while(c!=null&&c.moveToNext()&&n<6){
                n++;
                String content=c.getString(3)==null?"":c.getString(3);
                String ms=c.getString(5)==null?"":c.getString(5);
                StringBuilder sb=new StringBuilder();
                for(int i=0;i<content.length()&&i<200;i++){
                    char ch=content.charAt(i);
                    if(ch<0x20||ch==0x2005||ch==0x2006||ch==0x200a||ch>0x2000&&ch<0x2010)sb.append(String.format("<U+%04X>",(int)ch));
                    else sb.append(ch);
                }
                XposedBridge.log("鲸鲸: AT_DB now="+(System.currentTimeMillis()/1000L)+" createTime="+c.getLong(6)+" msgId="+c.getLong(7)+" type="+c.getInt(0)+" status="+c.getInt(1)+" isSend="+c.getInt(2)+" talker="+c.getString(3)
                        +" content="+sb+" msgSource="+(ms.length()>400?ms.substring(0,400):ms));
            }
            XposedBridge.log("鲸鲸: at_probe rows="+n);
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: at_probe 失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
    }

    /** 诊断：把库里最近一条引用消息的原始 XML 打出来，作为发送引用卡片的模板。 */
    static void probeQuote(){
        Object db=HookState.wechatDb;
        if(db==null){XposedBridge.log("鲸鲸: quote_probe 无 DB 句柄");return;}
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT type,content,status,isSend,msgId,msgSvrId FROM message WHERE type IN (822083633,49,922746929,889192497) ORDER BY msgId DESC LIMIT 8",
                    new String[0]);
            if(c==null){XposedBridge.log("鲸鲸: quote_probe 查询为空");return;}
            int n=0;
            while(c.moveToNext()&&n<3){
                n++;
                String content=c.getString(1);
                XposedBridge.log("鲸鲸: QUOTE_DB type="+c.getInt(0)+" status="+c.getInt(2)+" isSend="+c.getInt(3)
                        +" msgId="+c.getLong(4)+" msgSvrId="+c.getLong(5)+" len="+(content==null?0:content.length()));
            }
            XposedBridge.log("鲸鲸: quote_probe rows="+n);
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: quote_probe 失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
    }
}
