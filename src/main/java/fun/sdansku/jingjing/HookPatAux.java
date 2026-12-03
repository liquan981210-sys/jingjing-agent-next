package fun.sdansku.jingjing;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 拍一拍的识别：从数据库记录里认出「谁拍了谁」，并判断是否已处理过、是否是自己的回声。
 *
 * 从 {@link WechatHook} 拆出来是因为这是一组纯判定逻辑，输入是消息 XML 与发送者，
 * 输出是「要不要回拍」；与实际发送（{@link HookPatSend}）分开后各自都能单独看。
 */
final class HookPatAux {
    /** 工具类不创建实例。 */
    private HookPatAux() {}

    static void handlePatFromDb(long msgId,int type,String talker,String content,long createTime){
        if(talker==null||content==null)return;
        if(talker.startsWith("gh_"))return;
        String self=HookSelf.selfWxid();
        if(self.isEmpty())return;
        String[] r=parsePatRecord(content,self);
        String from=r[0],patted=r[1],tpl=r[2];
        XposedBridge.log("鲸鲸: PAT_DB msgId="+msgId+" type="+type+" talker="+talker+" from="+from+" me="+r[3]);
        if(from.isEmpty()||from.equals(self))return;
        if(isPatEcho(from,talker,r.length>4?r[4]:"0"))return; // 自己的回声
        if(patAlreadySubmitted(r.length>4?r[4]:"0",talker,from)){
            XposedBridge.log("鲸鲸: 拍一拍去重(轮询) msgId="+msgId);
            return;
        }
        boolean isRoom=talker.endsWith("@chatroom");
        boolean wxidForm=patted.startsWith("wxid_")||patted.equals(self);
        boolean pattedMe=isRoom?(wxidForm?patted.equals(self):r[3].equals("1")):true;
        if(!pattedMe){
            XposedBridge.log("鲸鲸: 拍一拍忽略(非拍我) talker="+talker);
            return;
        }
        String account=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                .getString("login_weixin_username","");
        try{
            JSONObject f=new JSONObject();
            f.put("t","pat");f.put("id","dbpat_"+msgId);f.put("account",account);
            f.put("talker",talker);f.put("from",from);
            f.put("patted",patted);f.put("pattedMe",true);
            f.put("text",tpl.isEmpty()?"[拍一拍]":tpl);
            f.put("at",SystemClock.elapsedRealtime());
            HookLink.putPending("dbpat_"+msgId,account,talker);
            XposedBridge.log("鲸鲸: 拍一拍已提交(轮询) talker="+talker+" from="+from);
            HookState.net.offer("dbpat_"+msgId,f.toString(),SystemClock.elapsedRealtime());
            if(HookState.patBackOn&&HookState.enabled&&HookState.autoSendOn&&!talker.endsWith("@chatroom")){
                Thread.sleep(1200);
                HookPatSend.sendPatNow(talker,from);
            }
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 轮询提交失败 "+t.getClass().getSimpleName());
        }
    }

    /**
     * 解析 <patMsg><records><record>…</record></records></patMsg>。
     * 返回 {fromUser, pattedUser, template, pattedMe("1"/"0")}，取第一条拍我的记录，
     * 否则取第一条记录。
     */
    static String[] parsePatRecord(String xml,String self){
        String outFrom="",outPatted="",outTpl="",outMe="0",outSvr="0";
        if(xml==null)return new String[]{"","","","0","0"};
        int pi=xml.indexOf("<patMsg>");
        if(pi<0)return new String[]{"","","","0","0"};
        int pend=xml.indexOf("</patMsg>",pi);
        String body=pend>pi?xml.substring(pi,pend):xml.substring(pi);
        int idx=0;
        while(true){
            int rs=body.indexOf("<record>",idx);
            if(rs<0)break;
            int re=body.indexOf("</record>",rs);
            if(re<0)break;
            String rec=body.substring(rs,re);
            String from=HookXml.tagOf(rec,"fromUser");
            String patted=HookXml.tagOf(rec,"pattedUser");
            String tpl=HookXml.tagOf(rec,"template");
            if(from.isEmpty())from=HookXml.tagOf(rec,"fromusername");
            if(patted.isEmpty())patted=HookXml.tagOf(rec,"pattedusername");
            String svr=HookXml.tagOf(rec,"svrId");
            boolean me=!self.isEmpty()&&patted.equals(self);
            if(outFrom.isEmpty()){outFrom=from;outPatted=patted;outTpl=tpl;outMe=me?"1":"0";outSvr=svr;}
            if(me){outFrom=from;outPatted=patted;outTpl=tpl;outMe="1";outSvr=svr;break;}
            idx=re+9;
        }
        return new String[]{outFrom,outPatted,outTpl,outMe,outSvr};
    }

    /**
     * 定位拍一拍所在会话：先用 svrId 从 message 表精确反查（群聊拍一拍在库里就是一条
     * 落在该群的 message 记录，talker 字段直接就是群 ID），查不到再退回会话时间窗口匹配。
     */
    static String lookupPatTalker(String from,String patted,String svr,long createdSec){
        if(svr!=null&&!svr.isEmpty()&&!"0".equals(svr)){
            try{
                Object db=HookState.wechatDb;
                if(db!=null){
                    android.database.Cursor c=null;
                    try{
                        c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                                "SELECT talker FROM message WHERE msgSvrId=? LIMIT 1",
                                new String[]{svr});
                        if(c!=null&&c.moveToFirst()){
                            String t=c.getString(0);
                            if(t!=null&&!t.isEmpty()){
                                XposedBridge.log("鲸鲸: 拍一拍按 svrId 定位 talker="+t+" svr="+svr);
                                return t;
                            }
                        }
                    }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                }
            }catch(Throwable ignored){}
        }
        // 兜底：拍一拍消息行的 msgSvrId 列常为 0，上一条查不到；改按内容里的 svrId 精确反查 talker
        if(svr!=null&&!svr.isEmpty()&&!"0".equals(svr)){
            try{
                Object db=HookState.wechatDb;
                if(db!=null){
                    android.database.Cursor c=null;
                    try{
                        c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                                "SELECT talker FROM message WHERE content LIKE ? AND type IN (922746929,889192497) ORDER BY msgId DESC LIMIT 1",
                                new String[]{"%"+svr+"%"});
                        if(c!=null&&c.moveToFirst()){
                            String t=c.getString(0);
                            if(t!=null&&!t.isEmpty()){
                                XposedBridge.log("鲸鲸: 拍一拍按 content+svrId 定位 talker="+t+" svr="+svr);
                                return t;
                            }
                        }
                    }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                }
            }catch(Throwable ignored){}
        }
        return HookPat.lookupTalkerForPat(from,patted,createdSec);
    }

    /**
     * 同一下拍一拍只向服务端提交一次。jw3.r.yj 回调、消息插入、DB 轮询三条路径抓到的是同一下，
     * 但帧 id 各不相同，服务端按 id 去重拦不住，会各生成一轮回复。这里按 svrId 统一去重；
     * svrId=0 的本地记录退化为「会话+发起人+30 秒桶」。
     */
    static boolean patAlreadySubmitted(String svr,String talker,String from){
        String key=(svr==null||svr.isEmpty()||"0".equals(svr))
                ?(talker+"|"+from+"|"+(System.currentTimeMillis()/30000L)):("s:"+svr);
        long now=SystemClock.elapsedRealtime();
        synchronized(HookState.patSeen){
            Long prev=HookState.patSeen.get(key);
            if(prev!=null&&now-prev<30000L)return true;
            HookState.patSeen.put(key,now);
            // 逐出最旧条，绝不 clear()：全清会让 30s 内刚放过的 svrId 再次触发
            if(HookState.patSeen.size()>256){
                java.util.Iterator<java.util.Map.Entry<String,Long>> it=HookState.patSeen.entrySet().iterator();
                if(it.hasNext()){it.next();it.remove();}
            }
            return false;
        }
    }

    /**
     * 拍一拍回声判定。自己回拍会由微信本地组装一条 pat 记录再走同一条回调，
     * 特征：在「群聊」里 from 等于群ID（不会等于个人微信号），或 svrId=0 且处于自己刚回拍后的保护窗口内，
     * 或 svrId=0 且 from 不是 wxid。
     * 注意：私聊里对方拍我时 talker 就是对方的 wxid，此时 from==talker 是**正常真拍**，绝不能当成回声丢掉！
     */
    static boolean isPatEcho(String from,String talker,String svr){
        if(from==null||from.isEmpty())return true;
        boolean isRoom=talker!=null&&talker.endsWith("@chatroom");
        if(isRoom&&from.equals(talker))return true;
        boolean noSvr=("0".equals(svr)||svr==null||svr.isEmpty());
        if(noSvr&&SystemClock.elapsedRealtime()<HookState.patBackGuardUntil)return true;
        if(noSvr&&!from.startsWith("wxid_"))return true;
        return false;
    }
}
