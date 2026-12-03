package fun.sdansku.jingjing;

import android.content.Context;
import android.database.Cursor;

import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 自身身份与会话判定：机器人自己的昵称与 wxid、判断系统账号、是不是斜杠命令、会话归属。
 *
 * 从 {@link WechatHook} 拆出来是因为这些是彼此独立的小工具，留在钩子类里只会挤占篇幅；
 * 每个方法都只做一件事，调用方按需取用。
 */
final class HookSelf {
    /** 工具类不创建实例。 */
    private HookSelf() {}

    static String selfNamesForGroup(String talker){
        String g=selfGlobalNick();
        String room=null;
        synchronized(HookState.selfGroupNicks){room=HookState.selfGroupNicks.get(talker);}
        if(room==null&&HookState.wechatDb!=null){
            Cursor c=null;
            try{
                c=(Cursor)XposedHelpers.callMethod(HookState.wechatDb,"E","chatroom",
                        new String[]{"selfDisplayName"},"chatroomname=?",new String[]{talker},null,null,null);
                if(c!=null&&c.moveToFirst())room=HookQuery.safeStr(c.getString(0));
            }catch(Throwable ignored){
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            if(room!=null){synchronized(HookState.selfGroupNicks){HookState.selfGroupNicks.put(talker,room);}}
        }
        if(room!=null&&!room.isEmpty()&&!room.equals(g)){
            return g.isEmpty()?room:(room+"\n"+g);
        }
        return g;
    }

    static String selfWxid(){
        String c=HookState.selfWxidCache;
        if(!c.isEmpty())return c;
        String wx="";
        try{
            Class<?> y1=XposedHelpers.findClassIfExists("l41.y1",HookState.loader);
            if(y1!=null){Object v=XposedHelpers.callStaticMethod(y1,"u");if(v instanceof String)wx=((String)v).trim();}
        }catch(Throwable ignored){}
        if(wx.isEmpty()){
            wx=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                    .getString("login_weixin_username","").trim();
        }
        if(!wx.isEmpty())HookState.selfWxidCache=wx;
        return wx;
    }

    static String selfGlobalNick(){
        try{
            return HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                    .getString("last_login_nick_name","").trim();
        }catch(Throwable ignored){return "";}
    }

    static boolean isSystemUser(String u,String self){
        if(u==null||u.isEmpty())return true;
        if(self!=null&&!self.isEmpty()&&u.equals(self))return true;
        if(u.startsWith("gh_")||u.endsWith("@app")||u.endsWith("@fakeuser"))return true;
        return WechatHook.SYS_USERS.contains(u);
    }

    static boolean looksLikeCommand(String text){
        if(text==null)return false;
        String t=text.trim();
        if(t.startsWith("/")||t.startsWith("\uFF0F"))return true;
        int split=t.indexOf(":\n");
        if(split>0&&split+2<t.length()){
            String rest=t.substring(split+2).trim();
            return rest.startsWith("/")||rest.startsWith("\uFF0F");
        }
        return false;
    }

    static boolean roomContains(String room,String member){
        if(room==null||member==null||member.isEmpty())return false;
        try{
            Object db=HookState.wechatDb;
            if(db==null)return false;
            android.database.Cursor c=null;
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT memberlist FROM chatroom WHERE chatroomname=?",
                        new String[]{room});
                if(c!=null&&c.moveToFirst()){
                    String list=c.getString(0);
                    if(list==null||list.isEmpty())return false;
                    for(String item:list.split(";")){
                        if(member.equals(item.trim()))return true;
                    }
                }
                return false;
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        }catch(Throwable ignored){return false;}
    }

    static boolean roomWindowHit(long conversationMs,long patMs){
        if(conversationMs<=0L)return false;
        return Math.abs(conversationMs-patMs)<=HookState.PAT_ROOM_WINDOW_MS;
    }

    static long convTimeToMillis(long raw){
        if(raw<=0L)return 0L;
        if(raw>1_000_000_000_000_000L)return raw/1000L;   // 微秒
        if(raw>1_000_000_000_000L)return raw;             // 毫秒
        return raw*1000L;                                 // 秒
    }
}
