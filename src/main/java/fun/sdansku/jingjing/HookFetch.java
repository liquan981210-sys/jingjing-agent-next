package fun.sdansku.jingjing;

import android.content.Context;
import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 从微信侧取数据回给桥：通讯录、表情清单、表情库统计。
 *
 * 从 {@link WechatHook} 拆出来是因为这几个都是「被动查询」——桥来问一次才读一次，
 * 不参与消息捕获与发送；拆开后改查询字段只需动这里。
 * 读的都是微信内部表，字段名随版本变化，因此每个字段读取都要能容忍缺失。
 */
final class HookFetch {
    /** 工具类不创建实例。 */
    private HookFetch() {}

    static void fetchContacts(final String req){
        HookState.sendJobs.execute(new Runnable(){public void run(){
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","contacts");
                resp.put("req",req);
                Object db=HookState.wechatDb;
                if(db==null){
                    resp.put("ok",false);
                    resp.put("err","微信数据库尚未就绪，请先打开一次微信聊天页面");
                    HookState.net.send(resp.toString());
                    return;
                }
                String self=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");

                // 1) Recent conversation order
                final Map<String,Integer> recentRank=new HashMap<>();
                Cursor rc=null;
                try{
                    rc=(Cursor)XposedHelpers.callMethod(db,"E","rconversation",
                            new String[]{"username"},null,null,null,null,"conversationTime DESC");
                    if(rc!=null){
                        int idx=0;
                        while(rc.moveToNext()&&idx<500){
                            String u=rc.getString(0);
                            if(u!=null&&!recentRank.containsKey(u))recentRank.put(u,idx++);
                        }
                    }
                }catch(Throwable ignored){
                }finally{if(rc!=null)try{rc.close();}catch(Throwable ignored){}}

                // 2) Optional chatroom displayname + selfDisplayName
                Map<String,String> roomNames=new HashMap<>();
                Cursor cr=null;
                try{
                    cr=(Cursor)XposedHelpers.callMethod(db,"E","chatroom",
                            new String[]{"chatroomname","displayname","selfDisplayName"},null,null,null,null,null);
                    if(cr!=null){
                        while(cr.moveToNext()){
                            String rn=cr.getString(0),dn=cr.getString(1),sn=cr.getString(2);
                            if(rn!=null&&dn!=null&&!dn.trim().isEmpty())roomNames.put(rn,dn.trim());
                            if(rn!=null&&sn!=null&&!sn.trim().isEmpty()){
                                synchronized(HookState.selfGroupNicks){HookState.selfGroupNicks.put(rn,sn.trim());}
                            }
                        }
                    }
                }catch(Throwable ignored){
                }finally{if(cr!=null)try{cr.close();}catch(Throwable ignored){}}

                // 3) Query rcontact: saved friends + all group chats (saved or unsaved)
                final List<JSONObject> rows=new ArrayList<>();
                Cursor cc=null;
                try{
                    cc=(Cursor)XposedHelpers.callMethod(db,"E","rcontact",
                            new String[]{"username","alias","conRemark","nickname"},
                            "(deleteFlag IS NULL OR deleteFlag=0) AND (verifyFlag IS NULL OR verifyFlag=0) AND ((type & 1) != 0 OR username LIKE '%@chatroom')",
                            null,null,null,null);
                    if(cc!=null){
                        while(cc.moveToNext()&&rows.size()<2000){
                            String u=cc.getString(0);
                            if(HookSelf.isSystemUser(u,self))continue;
                            String alias=HookQuery.safeStr(cc.getString(1));
                            String remark=HookQuery.safeStr(cc.getString(2));
                            String nick=HookQuery.safeStr(cc.getString(3));
                            boolean isGroup=u.endsWith("@chatroom");
                            String name;
                            if(isGroup){
                                if(!nick.isEmpty())name=nick;
                                else if(roomNames.containsKey(u))name=roomNames.get(u);
                                else name="未命名群聊 ("+(u.length()>8?u.substring(0,8):u)+")";
                            }else{
                                if(!remark.isEmpty()){
                                    name=(!nick.isEmpty()&&!remark.equals(nick))?(remark+" ("+nick+")"):remark;
                                }else if(!nick.isEmpty()){
                                    name=nick;
                                }else if(!alias.isEmpty()){
                                    name=alias;
                                }else{
                                    name=u;
                                }
                            }
                            JSONObject item=new JSONObject();
                            item.put("u",u);
                            item.put("n",name);
                            item.put("g",isGroup);
                            item.put("r",recentRank.containsKey(u));
                            rows.add(item);
                        }
                    }
                }finally{if(cc!=null)try{cc.close();}catch(Throwable ignored){}}

                // Sort: recent first (by recency), then groups, then friends, then by name
                Collections.sort(rows,new Comparator<JSONObject>(){
                    @Override public int compare(JSONObject a,JSONObject b){
                        Integer ra=recentRank.get(a.optString("u"));
                        Integer rb=recentRank.get(b.optString("u"));
                        if(ra!=null&&rb!=null)return Integer.compare(ra,rb);
                        if(ra!=null)return -1;
                        if(rb!=null)return 1;
                        boolean ga=a.optBoolean("g"),gb=b.optBoolean("g");
                        if(ga!=gb)return ga?-1:1;
                        return a.optString("n").compareToIgnoreCase(b.optString("n"));
                    }
                });

                JSONArray arr=new JSONArray();
                for(JSONObject row:rows)arr.put(row);
                resp.put("ok",true);
                resp.put("account",self);
                resp.put("items",arr);
                XposedBridge.log("鲸鲸: 联系人同步 count="+arr.length());
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 联系人查询失败 "+t.getClass().getSimpleName());
                try{
                    resp.put("ok",false);
                    resp.put("err","读取失败: "+t.getClass().getSimpleName());
                    HookState.net.send(resp.toString());
                }catch(Exception ignored){}
            }
        }});
    }

    /** Lists the account's saved (favorite) emojis from WeChat's EmojiInfo storage. */
    static void fetchEmojiList(final String req){
        HookState.imageJobs.execute(()->{
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","emoji_list");
                resp.put("req",req);
                Object db=HookState.wechatDb;
                if(db==null){resp.put("ok",false);resp.put("err","微信数据库尚未就绪，请先打开一次微信");HookState.net.send(resp.toString());return;}
                JSONArray items=new JSONArray();
                android.database.Cursor cur=null;
                try{
                    cur=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                            new String[]{"md5","catalog","name","type","size"},null,null,null,null,"lastUseTime DESC");
                    if(cur!=null){
                        java.util.HashSet<String> seenMd5=new java.util.HashSet<>();
                        int skipped=0;
                        while(cur.moveToNext()&&items.length()<200){
                            String raw=cur.getString(0);
                            if(raw==null){skipped++;continue;}
                            // 无效条目过滤：md5 必须是 32 位 hex（界面缩略图路由、模块侧文件名都按它拼），
                            // 大小写统一成小写，重复（同一 md5 多行）只登记一条
                            String md5=raw.trim().toLowerCase(java.util.Locale.ROOT);
                            if(!md5.matches("[0-9a-f]{32}")){skipped++;continue;}
                            if(!seenMd5.add(md5)){skipped++;continue;}
                            int catalog=cur.getInt(1);
                            // 153 是全局 emoji 解密 key 记录，17/49/50 是内置小表情/骰子/猜拳，不进待打标收藏库
                            if(catalog==153||catalog==17||catalog==49||catalog==50){skipped++;continue;}
                            int size=cur.getInt(4);
                            String nm=cur.getString(2)==null?"":cur.getString(2).trim();
                            JSONObject o=new JSONObject();
                            o.put("md5",md5);o.put("catalog",catalog);o.put("size",size);
                            o.put("name",nm.isEmpty()?("收藏表情 "+md5.substring(0,6)):nm);
                            items.put(o);
                        }
                        if(skipped>0)XposedBridge.log("鲸鲸: 表情列表过滤无效条目 skipped="+skipped);
                    }
                }catch(Throwable qe){XposedBridge.log("鲸鲸: EmojiInfo 查询异常 "+qe.getClass().getSimpleName()+" "+qe.getMessage());}
                finally{if(cur!=null)try{cur.close();}catch(Throwable ignored){}}
                resp.put("ok",true);
                resp.put("items",items);
                XposedBridge.log("鲸鲸: 表情列表同步 count="+items.length());
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 表情列表失败 "+t.getClass().getSimpleName());
                try{resp.put("ok",false);resp.put("err",t.getClass().getSimpleName());HookState.net.send(resp.toString());}catch(Exception ignored){}
            }
        });
    }

    /**
     * 一次性诊断：把 EmojiInfo 的列名和一行样本吐出来，并试探收藏表情的原图落在哪。
     * 只读，不改任何数据。用来确认「能不能稳定拿到表情原图」，拿到才做后续功能。
     */
    static void probeEmojiDb(){
        HookState.imageJobs.execute(()->{
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","emoji_probe");
                Object db=HookState.wechatDb;
                if(db==null){resp.put("ok",false);resp.put("err","db_not_ready");HookState.net.send(resp.toString());return;}
                JSONArray cols=new JSONArray();
                android.database.Cursor cur=null;
                JSONArray rows=new JSONArray();
                try{
                    cur=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                            new String[]{"*"},null,null,null,null,"lastUseTime DESC");
                    if(cur!=null){
                        int n=cur.getColumnCount();
                        for(int i=0;i<n;i++)cols.put(cur.getColumnName(i));
                        while(cur.moveToNext()){
                            JSONObject row=new JSONObject();
                            for(int i=0;i<n;i++){
                                String name=cur.getColumnName(i);
                                int type=cur.getType(i);
                                if(type==android.database.Cursor.FIELD_TYPE_BLOB){
                                    byte[] bb=cur.getBlob(i);
                                    row.put(name,"<blob "+(bb==null?0:bb.length)+"B>");
                                }else if(type==android.database.Cursor.FIELD_TYPE_NULL){
                                    row.put(name,JSONObject.NULL);
                                }else if(type==android.database.Cursor.FIELD_TYPE_INTEGER){
                                    row.put(name,cur.getLong(i));
                                }else{
                                    String v=cur.getString(i);
                                    if(v!=null&&v.length()>200)v=v.substring(0,200)+"…";
                                    row.put(name,v);
                                }
                            }
                            rows.put(row);
                        }
                    }
                }catch(Throwable t){resp.put("rowsErr",t.getClass().getSimpleName()+" "+t.getMessage());}
                finally{if(cur!=null)try{cur.close();}catch(Throwable ignored){}}
                resp.put("columns",cols);
                resp.put("rows",rows);
                resp.put("ok",true);
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                try{resp.put("ok",false);resp.put("err",t.getClass().getSimpleName());HookState.net.send(resp.toString());}catch(Exception ignored){}
            }
        });
    }
}
