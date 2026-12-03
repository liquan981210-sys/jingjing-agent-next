package fun.sdansku.jingjing;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;

import org.json.JSONArray;
import org.json.JSONObject;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 拍一拍：轮询验证码、从数据库记录里认出拍一拍、回拍。
 *
 * 从 {@link WechatHook} 拆出来是因为拍一拍自成一条链路——探测、识别、回拍、防重复，
 * 与消息捕获和表情收发都不交叉；它依赖的钩子状态通过包级成员访问。
 */
final class HookPat {
    /** 工具类不创建实例。 */
    private HookPat() {}

    /**
     * 拍一拍轮询。
     *
     * 以前首轮基线是 `SELECT ... WHERE content LIKE '%patMsg%' ORDER BY msgId DESC LIMIT 20`：
     * 没人拍过的时候没有任何行命中 msgId 索引，等于每 3 秒把整张 message 表扫一遍（大库直接卡 I/O）。
     * 现在：基线只取 `SELECT MAX(msgId) FROM message`（索引 O(1)），
     * 之后一律走 `msgId > ?` 的范围扫描，patMsg 只在 Java 侧做行内过滤。
     *
     * 这里不用 `type IN (...)` 白名单：实测不同场景（私聊/群聊/引用里的拍一拍）type 值并不一致，
     * 群聊那条根本不在 922746929/889192497 里，加白名单会静默漏拍。范围已经由 msgId 限定，
     * 每轮最多 50 行，代价可忽略。
     */
    static void pollPatOnce(){
        Object db=HookState.wechatDb;
        if(db==null)return;
        if(HookState.lastPatMsgId==0L){
            // 首次：只取最新 msgId 当基线，不扫全表
            long base=0L;
            android.database.Cursor bc=null;
            try{
                bc=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT MAX(msgId) FROM message",new String[0]);
                if(bc!=null&&bc.moveToFirst())base=bc.getLong(0);
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 拍一拍基线查询失败 "+t.getClass().getSimpleName());
                return;
            }finally{if(bc!=null)try{bc.close();}catch(Throwable ignored){}}
            if(base<=0L)return;
            HookState.lastPatMsgId=base;
            // 回补：只在「基线往前 2000 条」这个 msgId 区间里找最近 60 秒的拍一拍，
            // 索引范围扫描，不会全表；历史（超过 60 秒）照旧不补发。
            int backfilled=0;
            android.database.Cursor c=null;
            try{
                long floor=base-2000L;
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT msgId,type,talker,content,createTime FROM message"
                                +" WHERE msgId>? AND msgId<=? ORDER BY msgId DESC",
                        new String[]{String.valueOf(floor),String.valueOf(base)});
                long cutoff=System.currentTimeMillis()-60_000L;
                while(c!=null&&c.moveToNext()){
                    long mid=c.getLong(0);
                    String content=c.getString(3);
                    if(content==null||content.indexOf("patMsg")<0)continue;
                    long ct=c.getLong(4);
                    if(ct<cutoff)continue;
                    backfilled++;
                    try{HookPatAux.handlePatFromDb(mid,c.getInt(1),c.getString(2),content,ct);}
                    catch(Throwable t){XposedBridge.log("鲸鲸: 回补失败 "+t.getClass().getSimpleName());}
                }
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 拍一拍回补失败 "+t.getClass().getSimpleName());
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            XposedBridge.log("鲸鲸: 拍一拍基线 msgId="+base+" 回补"+backfilled+"条");
            return;
        }
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT msgId,type,talker,content,createTime FROM message"
                            +" WHERE msgId>? ORDER BY msgId ASC LIMIT 50",
                    new String[]{String.valueOf(HookState.lastPatMsgId)});
            if(c==null)return;
            long maxId=HookState.lastPatMsgId;
            java.util.List<Object[]> fresh=new java.util.ArrayList<>();
            while(c.moveToNext()){
                long mid=c.getLong(0);
                if(mid<=HookState.lastPatMsgId)continue;
                if(mid>maxId)maxId=mid;
                String content=c.getString(3);
                // LIKE 的等价物放在行内做：范围内最多 50 行，比让 SQLite 逐行跑 LIKE 更省
                if(content==null||content.indexOf("patMsg")<0)continue;
                fresh.add(new Object[]{mid,c.getInt(1),c.getString(2),content,c.getLong(4)});
            }
            if(fresh.isEmpty()){
                // 本批 50 行里没有拍一拍也要推进游标，否则每 3 秒重复扫同一段
                if(maxId>HookState.lastPatMsgId)HookState.lastPatMsgId=maxId;
                return;
            }
            // 游标先推进到本批最大值，避免「某条一直处理失败导致反复重扫」；
            // 处理失败的条目由 patSeen 去重 + 日志留痕，不再靠游标重试。
            if(maxId>HookState.lastPatMsgId)HookState.lastPatMsgId=maxId;
            for(Object[] row:fresh){
                long mid=(Long)row[0];
                try{
                    HookPatAux.handlePatFromDb(mid,(Integer)row[1],(String)row[2],(String)row[3],(Long)row[4]);
                }catch(Throwable t){
                    XposedBridge.log("鲸鲸: 轮询处理失败 msgId="+mid+" "+t.getClass().getSimpleName());
                }
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
    }

    static String lookupTalkerForPat(String from,String patted,long createdSec){
        String self=HookSelf.selfWxid();
        String privateTalker=from.equals(self)?patted:from;
        String hitRoom=null;
        long hitRoomAt=0L;
        String sharedRoom=null;
        long sharedAt=0L;
        long privateAt=0L;
        long createdMs=createdSec>0?createdSec*1000L:System.currentTimeMillis();
        try{
            Object db=HookState.wechatDb;
            if(db!=null){
                // 私聊会话行的时间戳：单独拍一拍常常不写 message 表，但会话时间会被刷新
                android.database.Cursor pc=null;
                try{
                    pc=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                            "SELECT conversationTime FROM rconversation WHERE username=? LIMIT 1",
                            new String[]{privateTalker});
                    if(pc!=null&&pc.moveToFirst())privateAt=HookSelf.convTimeToMillis(pc.getLong(0));
                }catch(Throwable ignored){
                }finally{if(pc!=null)try{pc.close();}catch(Throwable ignored){}}

                android.database.Cursor c=null;
                try{
                    c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                            "SELECT username,conversationTime FROM rconversation"
                                    +" WHERE username LIKE '%@chatroom'"
                                    +" ORDER BY conversationTime DESC LIMIT 30",
                            new String[0]);
                    if(c!=null){
                        while(c.moveToNext()){
                            String room=c.getString(0);
                            long convMs=HookSelf.convTimeToMillis(c.getLong(1));
                            if(!(HookSelf.roomContains(room,from)&&HookSelf.roomContains(room,patted)))continue;
                            if(convMs>sharedAt){sharedAt=convMs;sharedRoom=room;}
                            if(!HookSelf.roomWindowHit(convMs,createdMs))continue;
                            if(hitRoom!=null){
                                // 多个群同时落在窗口里：宁可丢弃也不发错群
                                XposedBridge.log("鲸鲸: 拍一拍会话歧义 hit="+hitRoom+" other="+room);
                                return "";
                            }
                            hitRoom=room;
                            hitRoomAt=convMs;
                        }
                    }
                }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            }
        }catch(Throwable ignored){}

        // 谁是这次拍的现场：私聊 vs 共同群，取会话时间更近的那个
        boolean privateFresh=privateAt>0L&&Math.abs(privateAt-createdMs)<=HookState.PAT_ROOM_WINDOW_MS;
        if(hitRoom!=null&&(!privateFresh||hitRoomAt>=privateAt)){
            return hitRoom;
        }
        if(privateFresh){
            XposedBridge.log("鲸鲸: 拍一拍判为私聊 talker="+privateTalker+" conv="+privateAt);
            return privateTalker;
        }
        if(hitRoom!=null)return hitRoom;
        // 私聊行还没时间戳、但你们有共同群：无法判定现场，宁可丢弃也不发错地方
        if(sharedRoom!=null){
            XposedBridge.log("鲸鲸: 拍一拍判不了现场(共同群="+sharedRoom+" 私聊conv="+privateAt+")");
            return "";
        }
        // 连共同群都没有：只可能是私聊
        if(privateTalker!=null&&!privateTalker.isEmpty()&&!privateTalker.endsWith("@chatroom")){
            XposedBridge.log("鲸鲸: 拍一拍兜底当私聊 talker="+privateTalker);
            return privateTalker;
        }
        return "";
    }

    /**
     * 拍一拍统一入口：jw3.r.yj(long svrId, nd5.af5 record)。
     * 字段 d=发起人 wxid，e=被拍人 wxid，f=文案模板，i=svrId。
     * 私聊与群聊都会走这里，talker 从当前聊天上下文取不到，由 record 反查。
     */
    /**
     * 拍一拍统一入口：jw3.r.yj(long svrId, nd5.af5 record)。
     * 字段 d=发起人 wxid，e=被拍人 wxid，f=文案模板，i=svrId。
     *
     * 这个回调比消息入库**早几十毫秒**触发，此刻 message 表里还没有这条记录，
     * 所以不能立刻定位会话，更不能拿「拍我的人 wxid」当回退（那正是把群拍当私聊的根因）。
     * 现在改成：延迟重试按 svrId 反查；查不到就放弃，交给时间上更准的 capture()/轮询路径。
     */
    static void onPatRecord(final String from,final String patted,final String tpl,final String svr){
        if(from.isEmpty()||patted.isEmpty())return;
        final String self=HookSelf.selfWxid();
        if(from.equals(self))return;
        if(!patted.equals(self)){
            XposedBridge.log("鲸鲸: 拍一拍忽略(非拍我) patted="+patted);
            return;
        }
        XposedBridge.log("鲸鲸: PAT_REC from="+from+" patted="+patted+" svr="+svr+" self="+self);
        HookState.sendJobs.execute(()->{
            try{
                String talker="";
                int tries=0;
                // 实测拍一拍落库比 yj 回调晚约 2.2 秒（私聊尤其明显），
                // 3 次 × 700ms 刚好差一点，这里放宽到 6 次 × 800ms 覆盖入库延迟。
                for(int i=0;i<6&&talker.isEmpty();i++){
                    if(i>0){
                        try{Thread.sleep(800);}catch(InterruptedException ignored){return;}
                    }
                    talker=HookPatAux.lookupPatTalker(from,patted,svr,System.currentTimeMillis()/1000L);
                    tries=i+1;
                }
                if(!talker.isEmpty()&&tries>1){
                    XposedBridge.log("鲸鲸: 拍一拍第 "+tries+" 次重试命中 talker="+talker+" svr="+svr);
                }
                if(talker.isEmpty()){
                    XposedBridge.log("鲸鲸: 拍一拍定位失败，交给 capture 或轮询 svr="+svr);
                    HookQuery.dumpRecentMessages("miss");
                    return;
                }
                if(HookPatAux.isPatEcho(from,talker,svr)){
                    XposedBridge.log("鲸鲸: 拍一拍忽略(回声) from="+from);
                    return;
                }
                if(HookPatAux.patAlreadySubmitted(svr,talker,from)){
                    XposedBridge.log("鲸鲸: 拍一拍去重 svr="+svr);
                    return;
                }
                String id="pat_"+svr+"_"+System.currentTimeMillis();
                String account=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                JSONObject f=new JSONObject();
                f.put("t","pat");f.put("id",id);f.put("account",account);
                f.put("talker",talker);f.put("from",from);
                f.put("patted",patted);f.put("pattedMe",true);
                f.put("text",tpl.isEmpty()?"[拍一拍]":tpl);
                f.put("at",SystemClock.elapsedRealtime());
                HookLink.putPending(id,account,talker);
                XposedBridge.log("鲸鲸: 拍一拍已提交 talker="+talker+" from="+from);
                HookState.net.offer(id,f.toString(),SystemClock.elapsedRealtime());
                if(HookState.patBackOn&&HookState.enabled&&HookState.autoSendOn&&talker.equals(from)){
                    // 只有私聊才由 hook 自动回拍；群聊交给模型决定（避免对群友无脑回拍）
                    Thread.sleep(1200);
                    HookPatSend.sendPatNow(talker,from);
                }
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 拍一拍提交失败 "+t.getClass().getSimpleName());
            }
        });
    }

    /** 一次性诊断：把微信库里最近的拍一拍原文抓出来，确认 8.0.79 的真实 XML 结构。 */
    static void probePat(final String req){
        HookState.imageJobs.execute(()->{
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","pat_probe_result");
                resp.put("req",req);
                XposedBridge.log("鲸鲸: pat_probe 开始 req="+req);
                Object db=HookState.wechatDb;
                if(db==null){resp.put("ok",false);resp.put("err","db_not_ready");HookState.net.send(resp.toString());return;}
                JSONArray rows=new JSONArray();
                android.database.Cursor c=null;
                try{
                    c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                            "SELECT type,isSend,createTime,talker,content FROM message WHERE type IN (922746929,889192497) ORDER BY msgId DESC LIMIT 8",
                            new String[0]);
                    if(c!=null){
                        while(c.moveToNext()&&rows.length()<6){
                            JSONObject o=new JSONObject();
                            o.put("type",c.getInt(0));
                            o.put("isSend",c.getInt(1));
                            o.put("createTime",c.getLong(2));
                            String tk=c.getString(3);
                            o.put("talker",tk==null?"":tk);
                            String ct=c.getString(4);
                            o.put("content",ct==null?"":(ct!=null&&ct.length()>120?ct.substring(0,120):ct));
                            o.put("len",ct==null?0:ct.length());
                            if(ct!=null){
                                int pi=ct.indexOf("<patMsg");
                                if(pi>=0)o.put("patRegion",ct.substring(pi,Math.min(ct.length(),pi+420)));
                            }
                            String[] pr=HookPatAux.parsePatRecord(ct,HookSelf.selfWxid());
                            o.put("pFrom",pr[0]);
                            o.put("pPatted",pr[1]);
                            o.put("pTpl",pr[2]);
                            o.put("pattedMe",pr[3]);
                            XposedBridge.log("鲸鲸: PAT_PARSE from="+pr[0]+" patted="+pr[1]+" me="+pr[3]);
                            rows.put(o);
                        }
                    }
                }catch(Throwable qe){
                    resp.put("qerr",qe.getClass().getSimpleName()+":"+qe.getMessage());
                }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                resp.put("ok",true);
                resp.put("self",HookSelf.selfWxid());
                resp.put("rows",rows);
                XposedBridge.log("鲸鲸: pat_probe rows="+rows.length());
                try{
                    File out=new File(HookState.context.getFilesDir(),"jj_pat_probe.json");
                    java.io.FileOutputStream fos=new java.io.FileOutputStream(out,false);
                    try{fos.write(resp.toString().getBytes("UTF-8"));fos.flush();}finally{fos.close();}
                    XposedBridge.log("鲸鲸: pat_probe 已写文件 rows="+rows.length());
                }catch(Throwable ignored){}
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: pat_probe 失败 "+t.getClass().getSimpleName());
                try{resp.put("ok",false);resp.put("err",t.getClass().getSimpleName());HookState.net.send(resp.toString());}catch(Exception ignored){}
            }
        });
    }
}
