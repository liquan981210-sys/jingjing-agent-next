package fun.sdansku.jingjing;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 消息捕获主钩子：从微信的收消息回调里取出正文、发送者、会话与附件，再决定要不要往下送。
 *
 * 从 {@link WechatHook} 拆出来是因为这是整个模块的入口，行数占了近十分之一；
 * 它与钩子注册、桥接往返、发送实现都不重叠，单独成类后才能看清收集逻辑本身。
 * 所有字段都来自微信对象（反射读取），因此每一步都要按「可能有、可能没有」处理。
 */
final class HookCapture {
    /** 工具类不创建实例。 */
    private HookCapture() {}

    static void capture(Object msg){
        try{
            int ty=XposedHelpers.getIntField(msg,"field_type"),sd=XposedHelpers.getIntField(msg,"field_isSend");
            if(HookState.DEBUG_DETAIL)XposedBridge.log("鲸鲸: 捕获 ty="+ty+" sd="+sd);
            // [诊断] 抓撤回 sysmsg 真实 type：非常规消息且内容含 revokemsg/撤回就记一行
            if(sd==0&&ty!=1&&ty!=3&&ty!=34&&ty!=47&&ty!=49&&(ty&0xFFFF)!=49&&ty!=0x37000031&&ty!=0x35000031){
                try{
                    String _ct=(String)XposedHelpers.getObjectField(msg,"field_content");
                    if(_ct!=null&&(_ct.contains("revokemsg")||_ct.contains("撤回"))){
                        XposedBridge.log("鲸鲸: ODD_REVOKE ty="+ty+" sd="+sd+" ct="+(_ct.length()>320?_ct.substring(0,320):_ct));
                    }
                }catch(Throwable ignored){}
            }
            // 撤回 sysmsg：微信 8.0.79 实际 type=0x10002710（低16位=10000），content 是「"xxx" 撤回了一条消息」纯文本
            if((ty&0xFFFF)==10000||ty==10002){
                try{
                    String tk=(String)XposedHelpers.getObjectField(msg,"field_talker");
                    String ct=(String)XposedHelpers.getObjectField(msg,"field_content");
                    boolean revoke=ct!=null&&(ct.contains("撤回了一条消息")||ct.contains("revokemsg")||ct.toLowerCase().contains("recalled a message"));
                    if(revoke){
                        long rcreated=0L;
                        try{ rcreated=XposedHelpers.getLongField(msg,"field_createTime"); }catch(Throwable ignored){}
                        if(rcreated>0&&rcreated<100_000_000_000L)rcreated*=1000L;
                        if(rcreated>0&&System.currentTimeMillis()-rcreated>180000L)return;
                        String newmsgid=HookQuery.xmlTag(ct,"newmsgid");
                        String replace=HookQuery.xmlTag(ct,"replacemsg");
                        if(replace==null||replace.isEmpty())replace=ct.trim();
                        String key="revoke:"+tk+":"+(newmsgid==null||newmsgid.isEmpty()?Integer.toHexString(ct.hashCode()):newmsgid);
                        synchronized(HookState.seen){ if(HookState.seen.containsKey(key))return; HookState.seen.put(key,true); if(HookState.seen.size()>1024)HookState.seen.remove(HookState.seen.keySet().iterator().next()); }
                        JSONObject ev=new JSONObject();
                        ev.put("t","event");ev.put("event","message.recall");ev.put("talker",tk==null?"":tk);
                        JSONObject d=new JSONObject();
                        d.put("newmsgid",newmsgid==null?"":newmsgid);
                        d.put("replace",replace);
                        ev.put("data",d);
                        if(HookState.net.connected)HookState.net.send(ev.toString());
                        XposedBridge.log("鲸鲸: 撤回事件 talker="+(tk==null?"":tk)+" text="+(replace==null?"":(replace.length()>60?replace.substring(0,60):replace)));
                    }
                }catch(Throwable t){XposedBridge.log("鲸鲸: 撤回事件异常 "+t.getClass().getSimpleName());}
                if((ty&0xFFFF)==10000||ty==10002)return;
            }
            if(sd!=0||(ty!=1&&ty!=3&&ty!=34&&ty!=47&&ty!=49&&(ty&0xFFFF)!=49
                    &&ty!=0x37000031&&ty!=0x35000031))return;
            boolean image=ty==3;
            boolean voice=ty==34;
            boolean emoji=ty==47;
            if(image&&!HookState.imageOn)return;
            if(voice&&!HookState.voiceOn)return;
            if(emoji&&!HookState.emojiOn)return;
            boolean pat=(ty==0x37000031||ty==0x35000031);
            String talker=(String)XposedHelpers.getObjectField(msg,"field_talker");
            String text=(String)XposedHelpers.getObjectField(msg,"field_content");
            boolean quote=false;
            String quoteText="";
            String docXmlForRead=null;
            // 引用消息在 8.0.79 里是 0x31000031(822083633)，基础类型仍是 49；拍一拍也是低 16 位 0x31，需排除
            if((ty&0xFFFF)==49&&!pat){
                // 只认引用消息：appmsg type=57，且 refermsg 里被引用的是我自己
                String appType=HookQuery.xmlTag(text,"type");
                if("6".equals(appType)){
                    // 文件消息：等白名单与 enabled 校验通过后再读本地文件，别对未授权会话扫盘
                    docXmlForRead=text;
                    String docTitle=HookQuery.xmlTag(text,"title");
                    try{
                        String attach=HookQuery.xmlTag(text,"appattach");
                        String cdn=HookQuery.xmlTag(attach,"cdnattachurl");
                        String aes=HookQuery.xmlTag(attach,"aeskey");
                        String total=HookQuery.xmlTag(attach,"totallen");
                        String ext=HookQuery.xmlTag(attach,"fileext");
                        String aid=HookQuery.xmlTag(attach,"attachid");
                        String md5=HookQuery.xmlTag(attach,"md5");
                        String key=HookQuery.xmlTag(attach,"key");
                        XposedBridge.log("鲸鲸: file_msg title="+docTitle
                                +" total="+total+" ext="+ext
                                +" cdn="+(cdn.isEmpty()?"-":cdn.substring(0,Math.min(70,cdn.length())))
                                +" aesLen="+aes.length()+" aidLen="+aid.length()
                                +" md5="+(md5.isEmpty()?"-":md5.substring(0,Math.min(12,md5.length())))
                                +" keyLen="+key.length()
                                +" attachLen="+attach.length());
                    }catch(Throwable ignored){}
                    text=docTitle.trim().isEmpty()?"[文件]":"[文件] "+docTitle.trim();
                }else{
                if(!"57".equals(appType)){
                    HLog.d("APPMSG","appType="+appType+" len="+(text==null?0:text.length()));
                    return;
                }
                String refer=HookQuery.xmlTag(text,"refermsg");
                String refUser=HookQuery.xmlTag(refer,"chatusr");
                String self=HookSelf.selfWxid();
                // 群里保留「说话人:\n」前缀，否则后续 sender 会丢失退化成群 ID
                String rawPrefix="";
                if(talker.endsWith("@chatroom")){
                    int sp=text.indexOf(":\n");
                    if(sp>0&&sp<128)rawPrefix=text.substring(0,sp+2);
                }
                String title=HookQuery.xmlTag(text,"title");
                String body=title.trim().isEmpty()?"（引用了消息）":title;
                if(!self.isEmpty()&&!refUser.isEmpty()&&refUser.equals(self)){
                    String quoteRaw=text;
                    quoteText=HookQuery.xmlTag(refer,"content");
                    if(quoteText.length()>200)quoteText=quoteText.substring(0,200);
                    text=rawPrefix+(title.trim().isEmpty()?"（引用了你的消息）":title);
                    quote=true;
                    XposedBridge.log("鲸鲸: 引用本人消息 ref="+refUser+" quote="+quoteText.length()+" 字");
                    if(HookState.DEBUG_DETAIL)XposedBridge.log("鲸鲸: QUOTE_RAW "+(quoteRaw.length()>1500?quoteRaw.substring(0,1500):quoteRaw));
                }else{
                    // 引用的是别人（或 chatusr 缺失）：不标 quoteSelf，保留发送者前缀往下走，
                    // 这样如果引用别人的同时还 @ 了我，依然能正常响应；没 @ 我则会进背景不乱插嘴
                    quote=false;
                    text=rawPrefix+body;
                    XposedBridge.log("鲸鲸: 引用非本人，转普通判定 refUser="+refUser);
                }
            }
                }
            if(pat&&HookState.DEBUG_DETAIL)XposedBridge.log("鲸鲸: PAT_RAW ty="+ty+" "+(text==null?"null":(text.length()>600?text.substring(0,600):text)));
            if(pat&&!HookState.patOn)return;
            long created=XposedHelpers.getLongField(msg,"field_createTime");
            if(created>0&&created<100_000_000_000L)created*=1000L;
            if(talker==null||talker.length()>150||created<HookState.started||System.currentTimeMillis()-created>90000)return;
            if(talker.startsWith("gh_")||talker.equals("weixin"))return;
            if(!image&&!voice&&!emoji&&!pat&&(text==null||text.length()>4000))return;
            String account=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE).getString("login_weixin_username","");
            String who=account.isEmpty()?"self":account;
            try{
                JSONObject observed=new JSONObject();
                observed.put("t","chat");observed.put("talker",who+"|"+talker);
                if(HookState.net.connected)HookState.net.send(observed.toString());
            }catch(Exception ignored){}
            if(!WechatHook.allowHit(HookState.allowed,account,talker)){
                if(docXmlForRead!=null)XposedBridge.log("鲸鲸: doc_gate allow=false"
                        +" accLen="+account.length()
                        +" acc="+(account.length()>8?account.substring(0,8)+"…":account)
                        +" talker="+talker
                        +" setN="+HookState.allowed.size()
                        +" direct="+HookState.allowed.contains(account+"|"+talker)
                        +" sample="+(HookState.allowed.isEmpty()?"-":HookState.allowed.iterator().next()));
                return;
            }
            if(!HookState.enabled&&(image||voice||emoji||pat||!HookSelf.looksLikeCommand(text))){
                if(docXmlForRead!=null)XposedBridge.log("鲸鲸: doc_gate enabled=false cmd="+HookSelf.looksLikeCommand(text));
                return;
            }
            if(docXmlForRead!=null){
                if(HookState.diag)XposedBridge.log("鲸鲸: doc_read start");
                text=HookQuery.readDocument(docXmlForRead);
                if(HookState.diag)XposedBridge.log("鲸鲸: doc_read done len="+(text==null?0:text.length()));
            }
            long sid=XposedHelpers.getLongField(msg,"field_msgSvrId");
            long lid=XposedHelpers.getLongField(msg,"field_msgId");
            if(sid==0&&lid==0)return;
            String id=(sid!=0)?(talker+":"+sid):(talker+":0:"+lid);
            synchronized(HookState.seen){if(HookState.seen.containsKey(id))return;HookState.seen.put(id,true);if(HookState.seen.size()>1024)HookState.seen.remove(HookState.seen.keySet().iterator().next());}
            HookLink.rememberTrigger(id,talker,text,sid,created,image,voice,emoji,pat);
            long at=SystemClock.elapsedRealtime();
            String caption=image?"[图片]":(voice?"[语音]":(emoji?"[表情包]":(pat?"[拍一拍]":text)));
            Bundle data=new Bundle();data.putString("id",id);data.putString("account",account);data.putString("talker",talker);data.putString("text",caption);data.putLong("at",at);
            synchronized(HookState.pending){HookState.pending.put(id,new Bundle(data));if(HookState.pending.size()>64)HookState.pending.remove(HookState.pending.keySet().iterator().next());}
            if(pat){
                final String idF=id,talkerF=talker,accountF=account;
                final long atF=at;
                final String patXml=text;
                if(isRecentText(talker,patXml))return;
                HookState.imageJobs.execute(()->{
                    try{
                        String self=HookSelf.selfWxid();
                        String[] r=HookPatAux.parsePatRecord(patXml,self);
                        String from=r[0],patted=r[1],tpl=r[2];
                        XposedBridge.log("鲸鲸: PAT_DIAG talker="+talkerF+" from="+from
                                +" patted="+(patted==null?"":(patted.length()>40?patted.substring(0,40):patted))
                                +" me="+r[3]+" svr="+(r.length>4?r[4]:"?")+" self="+self);
                        if(from.isEmpty())return;
                        if(from.equals(self))return;
                        // 自己的回拍回声：from 会等于会话ID，忽略，防自激循环
                        // 本地回拍回声 svrId=0，服务器下发的真实拍一拍 svrId>0
                        String svr=r.length>4?r[4]:"0";
                        // 自己回拍产生的本地回声（from=会话ID 或 svrId=0 的非 wxid 记录）一律丢弃，
                        // 否则回拍会不断触发新的回拍，形成自激循环。
                        if(HookPatAux.isPatEcho(from,talkerF,svr)){
                            XposedBridge.log("鲸鲸: 拍一拍忽略(自己回声) talker="+talkerF+" from="+from);
                            return;
                        }
                        if(HookPatAux.patAlreadySubmitted(svr,talkerF,from)){
                            XposedBridge.log("鲸鲸: 拍一拍去重(插入路径) svr="+svr);
                            return;
                        }
                        // 群聊：pattedUser 是真 wxid 才比对 self；模板文本形态无法判定，按拍我处理。
                        // 私聊：一对一只可能是对方拍我（from==self 已排除）。
                        boolean isRoom=talkerF.endsWith("@chatroom");
                        boolean pattedMe=isRoom?(!self.isEmpty()&&patted.equals(self)):true;
                        if(!pattedMe){
                            XposedBridge.log("鲸鲸: 拍一拍忽略(非拍我) talker="+talkerF);
                            return;
                        }
                        JSONObject f=new JSONObject();
                        f.put("t","pat");f.put("id",idF);f.put("account",accountF);
                        f.put("talker",talkerF);f.put("from",from);
                        f.put("patted",patted);f.put("pattedMe",pattedMe);
                        f.put("text",tpl.isEmpty()?"[拍一拍]":tpl);
                        f.put("at",atF);
                        XposedBridge.log("鲸鲸: 拍一拍已提交 from="+from+" talker="+talkerF+" me="+pattedMe);
                        HookState.net.offer(idF,f.toString(),atF);
                        if(HookState.patBackOn&&HookState.enabled&&HookState.autoSendOn&&!talkerF.endsWith("@chatroom")){
                            Thread.sleep(1200);
                            HookPatSend.sendPatNow(talkerF,from);
                        }
                    }catch(Throwable t){XposedBridge.log("鲸鲸: 拍一拍处理失败 "+t.getClass().getSimpleName());}
                });
                return;
            }
            if(emoji){
                if(talker.endsWith("@chatroom"))return;
                final String idF=id,talkerF=talker,accountF=account;
                final long atF=at;
                final String emojiMd5=HookXml.xmlAttr(text,"md5");
                final String emojiThumb=HookImage.imagePath(msg);
                if(emojiMd5.isEmpty()||HookImageSend.isRecentImage("e_"+emojiMd5,null))return;
                HookState.imageJobs.execute(()->{
                    try{
                        String b64=HookMedia.encodeImage(emojiThumb);
                        JSONObject f=new JSONObject();
                        f.put("t","emoji");f.put("id",idF);f.put("account",accountF);
                        f.put("talker",talkerF);f.put("md5",emojiMd5);
                        f.put("b64",b64==null?"":b64);f.put("at",atF);
                        XposedBridge.log("鲸鲸: 表情包已提交 md5="+emojiMd5+" b64="+(b64==null?0:b64.length()));
                        HookState.net.offer(idF,f.toString(),atF);
                    }catch(Throwable t){XposedBridge.log("鲸鲸: 表情包处理失败 "+t.getClass().getSimpleName());}
                });
                return;
            }
            if(voice){
                if(talker.endsWith("@chatroom"))return;
                final String idF=id,talkerF=talker,accountF=account;
                final long atF=at;
                final String rawVoice=HookImage.imagePath(msg);
                if(rawVoice==null||rawVoice.isEmpty()||HookImageSend.isRecentImage("v_"+rawVoice,null))return;
                final String trans=HookXml.safeFieldStr(msg,"field_transContent");
                final int sec=HookMedia.parseVoiceSec(text);
                HookState.imageJobs.execute(()->{
                    try{
                        File amr=HookVoice.pollVoiceFile(rawVoice,4000L);
                        String wavB64="";
                        if(amr!=null){
                            byte[] wav=HookMedia.decodeSilkToWav(amr);
                            if(wav!=null&&wav.length>44){
                                wavB64=Base64.encodeToString(wav,Base64.NO_WRAP);
                            }
                        }
                        if(wavB64.isEmpty()&&trans.isEmpty()){
                            XposedBridge.log("鲸鲸: 语音解码失败或未落盘 raw="+HookImage.tail(rawVoice));
                            return;
                        }
                        JSONObject f=new JSONObject();
                        f.put("t","voice");f.put("id",idF);f.put("account",accountF);
                        f.put("talker",talkerF);f.put("wav",wavB64);
                        f.put("sec",sec);f.put("trans",trans);f.put("at",atF);
                        XposedBridge.log("鲸鲸: 语音已提交 wavB64="+wavB64.length()+" sec="+sec);
                        HookState.net.offer(idF,f.toString(),atF);
                    }catch(Throwable t){
                        XposedBridge.log("鲸鲸: 语音处理失败 "+t.getClass().getSimpleName());
                    }
                });
                return;
            }
            if(!image){
                if(isRecentText(talker,text))return;
                JSONObject frame=new JSONObject();
                frame.put("t","msg");frame.put("id",id);frame.put("account",account);frame.put("talker",talker);frame.put("text",text);frame.put("at",at);
                if(quote){frame.put("quoteSelf",true);frame.put("quote",quoteText);}
                if(talker.endsWith("@chatroom")){
                    String sn=HookSelf.selfNamesForGroup(talker);
                    if(!sn.isEmpty())frame.put("selfNick",sn);
                    // 从微信原始 msgsource 读取真正被 @ 的 wxid 列表，彻底告别文本猜词
                    String atList=atUserList(msg);
                    String selfK=HookSelf.selfWxid();
                    boolean atSelf=!selfK.isEmpty()&&!atList.isEmpty()&&atList.contains(selfK);
                    boolean hasAt=text.indexOf('@')>=0||text.indexOf('\uFF20')>=0;
                    if(atSelf){
                        frame.put("atSelf",true);
                    }else if(!atList.isEmpty()||(HookState.atListReliable&&hasAt)){
                        frame.put("atOtherOnly",true);
                    }
                }
                if(HookState.DEBUG_DETAIL)XposedBridge.log("鲸鲸: 已提交会话消息");
                HookState.net.offer(id,frame.toString(),at);
                return;
            }
            final String idF=id,talkerF=talker,accountF=account;
            final long atF=at,sidF=sid;
            String imgSender="";
            if(talker.endsWith("@chatroom")&&text!=null){
                int sp=text.indexOf(":\n");
                if(sp>0&&sp<128)imgSender=text.substring(0,sp).trim();
            }
            final String imgSenderF=imgSender;
            final String raw=HookImage.imagePath(msg);
            final String[] meta=HookImageSend.extractImageMeta(msg,text);
            if(HookImageSend.isRecentImage(raw,meta[2]))return;
            // 图片从 CDN 下载解码要好几秒，而群里的 @ 文本是立刻到的。
            // 这里先发一个「图在路上」的轻量通知（只带会话 ID，不带内容），
            // 让服务侧决定是否等一等，避免回复「我没看到图」。
            try{
                if(talkerF.endsWith("@chatroom")){
                    JSONObject pend=new JSONObject();
                    pend.put("t","img_pending");pend.put("talker",talkerF);
                    HookState.net.send(pend.toString());
                    XposedBridge.log("鲸鲸: 图片待到达通知 talker="+talkerF);
                }
            }catch(Throwable ignored){}
            HookState.imageJobs.execute(new Runnable(){public void run(){
                try{
                    String b64=HookMedia.encodeBestImage(raw,meta[0],meta[1],meta[2],meta[3],sidF);
                    if(b64==null){XposedBridge.log("鲸鲸: 图片取不到或过大 raw="+HookImage.tail(raw));return;}
                    JSONObject f=new JSONObject();
                    f.put("t","img");f.put("id",idF);f.put("account",accountF);f.put("talker",talkerF);
                    if(!imgSenderF.isEmpty())f.put("sender",imgSenderF);
                    f.put("text","[图片]");f.put("b64",b64);f.put("at",atF);
                    XposedBridge.log("鲸鲸: 图片已提交 b64="+b64.length());
                    HookState.net.offer(idF,f.toString(),atF);
                }catch(Throwable t){XposedBridge.log("鲸鲸: 图片编码失败 "+t.getClass().getSimpleName());}
            }});
        }catch(Throwable ignored){}
    }

    /**
     * 读入站 msgsource 里的 atuserlist（微信自己发 @ 也写在这里）。
     * 兼容 String 与 byte[] 字段；取不到返回空串（调用方自动退回文本匹配）。
     */
    static String atUserList(Object msg){
        for(String field:new String[]{"field_msgSource","field_msg_src","field_lvBuffer","field_reserved"}){
            String raw="";
            try{
                Object v=XposedHelpers.getObjectField(msg,field);
                if(v instanceof String)raw=(String)v;
                else if(v instanceof byte[])raw=new String((byte[])v,java.nio.charset.StandardCharsets.UTF_8);
            }catch(Throwable ignored){}
            if(raw.isEmpty()||raw.indexOf("atuserlist")<0)continue;
            String list=HookQuery.xmlTag(HookQuery.xmlTag(raw,"msgsource"),"atuserlist");
            if(list==null||list.isEmpty())list=HookQuery.xmlTag(raw,"atuserlist");
            if(list==null)list="";
            if(!list.isEmpty()&&!HookState.atListReliable){
                HookState.atListReliable=true;
                XposedBridge.log("鲸鲸: atuserlist 字段确认 field="+field);
            }
            return list;
        }
        return "";
    }

    /** Skips duplicate hook callbacks for the same chat+text within 3s. */
    static boolean isRecentText(String talker,String text){
        String key=talker+"\u0000"+text;
        long now=SystemClock.elapsedRealtime();
        // 同一条消息会被多个 hook 方法捕获，必须去重；但「在吗」这种极短文本
        // 用户真的会连发，窗口给 3 秒会把后面几条当重复吞掉。短文本用 800ms 就够挡多路径，
        // 长文本仍用 3 秒（长文本重复推送更可能是同一条）。
        long window=(text!=null&&text.length()<=6)?800L:3000L;
        synchronized(HookState.recentTexts){
            Long prev=HookState.recentTexts.get(key);
            if(prev!=null&&now-prev<window)return true;
            HookState.recentTexts.remove(key);
            HookState.recentTexts.put(key,now);
            while(HookState.recentTexts.size()>128)HookState.recentTexts.remove(HookState.recentTexts.keySet().iterator().next());
        }
        return false;
    }
}
