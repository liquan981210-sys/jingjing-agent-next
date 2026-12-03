package fun.sdansku.jingjing;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 与本地桥的往返：读密钥、握手、收命令、分发到各类发送。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块是「一行 JSON 进来、一个动作出去」的分发层，
 * 它要调用几乎所有的发送实现，因而依赖面最宽——单独成类反而让钩子类清爽。
 * 密钥只从私有目录读，读到才算握手成功；命令必须先判断是不是管理员/白名单。
 */
final class HookLink {
    /** 工具类不创建实例。 */
    private HookLink() {}

    /** Frames arriving from the module service: cfg and send. */
    static void handle(String line){
        try{
            JSONObject o=new JSONObject(line);
            String type=o.optString("t","");
            if("cfg".equals(type)){
                HookState.enabled=o.optBoolean("enabled",false);
                String list=o.optString("allow","");
                HookState.allowed=new HashSet<>(Arrays.asList(list.trim().split("[\\s,，]+")));
                HookState.imageOn=o.optBoolean("img",true);
                HookState.voiceOn=o.optBoolean("voice",true);
                HookState.emojiOn=o.optBoolean("emoji",true);
                HookState.diag=o.optBoolean("diag",false);
                HookState.patOn=o.optBoolean("pat",true);
                HookState.patBackOn=o.optBoolean("patBack",true);
                HookState.autoSendOn=o.optBoolean("autoSend",false);
                HookState.quoteReplyOn=o.optBoolean("quoteReply",true);
                HookState.patBackChance=Math.max(0,Math.min(100,o.optInt("patBackChance",100)));
                HookState.replyDelayMin=Math.max(0,Math.min(120,o.optInt("replyDelayMin",0)));
                HookState.replyDelayMax=Math.max(0,Math.min(120,o.optInt("replyDelayMax",1)));
                boolean ka=o.optBoolean("keepAlive",true);
                if(ka!=HookState.keepAliveOn){
                    HookState.keepAliveOn=ka;
                    if(ka)HookKeepAlive.scheduleKeepAlive(1000);else HookKeepAlive.stopKeepAlive();
                }
                return;
            }
            if("send".equals(type)){deliver(o.optString("id",""),o.optString("text",""));return;}
            if("say".equals(type)){deliverSay(o.optString("id",""),o.optString("talker",""),o.optString("text",""));return;}
            if("get_contacts".equals(type)){HookFetch.fetchContacts(o.optString("req",""));return;}
            if("send_img".equals(type)){HookDeliver.deliverImage(o.optString("id",""),o.optString("talker",""),o.optString("b64",""),o.optBoolean("raw",false));return;}
            if("send_voice".equals(type)){HookDeliver.deliverVoice(o.optString("id",""),o.optString("talker",""),o.optString("pcm",""),o.optInt("rate",24000),o.optInt("ms",2000));return;}
            if("get_emoji".equals(type)){HookFetch.fetchEmojiList(o.optString("req",""));return;}
            if("file_req".equals(type)){HookState.sendJobs.execute(()->HookQuery.deliverByName(o.optString("req",""),o.optString("name","")));return;}
            if("db_query".equals(type)){HookQuery.answerDbQuery(o);return;}
            if("revoke_last".equals(type)){HookDeliver.deliverRevokeLast(o.optString("id",""),o.optString("talker",""));return;}
            if("send_emoji".equals(type)){HookDeliver.deliverEmoji(o.optString("id",""),o.optString("talker",""),o.optString("md5",""));return;}
            if("send_file".equals(type)){HookFile.deliverFile(o.optString("id",""),o.optString("talker",""),o.optString("name",""),o.optString("b64",""));return;}
            if("send_pat".equals(type)){HookDeliver.deliverPat(o.optString("id",""),o.optString("talker",""),o.optString("user",""));return;}
            if("pat_probe".equals(type)){HookState.sendJobs.execute(()->HookPat.probePat(o.optString("req","")));return;}
            if("quote_probe".equals(type)){HookState.sendJobs.execute(()->HookProbe.probeQuote());return;}
            if("at_probe".equals(type)){HookState.sendJobs.execute(()->HookProbe.probeAt());return;}
            if("send_at".equals(type)){HookDeliver.deliverAt(o.optString("id",""),o.optString("talker",""),o.optString("user",""),o.optString("text",""));return;}
            if("emoji_probe".equals(type)){HookFetch.probeEmojiDb();return;}
            if("emoji_blob".equals(type)){HookEmoji.deliverEmojiBlob(o.optString("req",""),o.optString("md5",""));return;}
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: handle 异常 "+t.getClass().getSimpleName()+" "+t.getMessage());
        }
    }

    /** 像人一样先「打字」再发：随机等 delayMin~delayMax 秒（后台线程等待，不卡主线程）。 */
    static void deliver(final String id,final String text){
        int lo=Math.min(HookState.replyDelayMin,HookState.replyDelayMax);
        int hi=Math.max(HookState.replyDelayMin,HookState.replyDelayMax);
        int delay=(hi<=0)?0:(lo+(hi>lo?java.util.concurrent.ThreadLocalRandom.current().nextInt(hi-lo+1):0));
        if(delay<=0){
            // deliverNow 自己会把活派到 sendJobs，这里不必再绕一次主线程
            deliverNow(id,text);
            return;
        }
        XposedBridge.log("鲸鲸: 延迟发送 "+delay+"s");
        Thread th=new Thread(()->{
            try{Thread.sleep(delay*1000L);}catch(InterruptedException ignored){}
            deliverNow(id,text);
        },"jingjing-typing");
        th.setDaemon(true);
        th.start();
    }

    static void deliverNow(final String id,final String text){
        // 整个发送流程（校验 + 写引用卡片 + 重试 + 回执）都放后台：只有 queue.g(scene) 回主线程。
        // 以前 main.post 包住全部，insertAppMsg 写库 + 600ms 重试 sleep 都压在微信主线程上。
        HookState.sendJobs.execute(()->{
            Bundle item;
            synchronized(HookState.pending){item=HookState.pending.remove(id);}
            if(item==null||!WechatHook.allowHit(HookState.allowed,item.getString("account"),item.getString("talker")))return;
            String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE).getString("login_weixin_username","");
            if(!currentAccount.isEmpty()&&!currentAccount.equals(item.getString("account")))return;
            if(SystemClock.elapsedRealtime()-item.getLong("at")>90000||text.isEmpty()||text.length()>2000)return;
            final String talkerF=item.getString("talker");
            final String body=text;
            final long[] out={0L};
            // 引用卡片只落库一次：以前重试会再 insert 一条，群里出现两张一样的卡片
            final long[] inserted={0L};
            // ack 放到完成回调里发：重试现在是 600ms 后二次排队，同步 return 的值不能代表最终结果
            final WechatHook.SendDone done=(ok,msgId)->{
                String state=ok?"已提交微信队列 · 送达待确认":"发送失败 · 已重试一次仍不行";
                try{
                    JSONObject ack=new JSONObject();
                    ack.put("t","sent");ack.put("id",id);ack.put("state",state);ack.put("queued",ok);
                    HookState.net.send(ack.toString());
                }catch(Exception ignored){}
            };
            HookAck.sendWithRetry("文本",()->{
                Object scene=null;
                long lid=inserted[0];
                if(HookState.quoteReplyOn&&lid<=0){
                    String qx=HookSender.buildQuoteXml(id,talkerF,body);
                    if(qx!=null){
                        lid=HookSender.insertAppMsg(talkerF,qx);
                        if(lid>0)inserted[0]=lid;
                        if(lid>0){
                            XposedBridge.log("鲸鲸: 引用卡片已入库 talker="+talkerF+" localId="+lid
                                    +" len="+qx.length());
                            scene=XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.tencent.mm.pluginsdk.model.app.d4",HookState.loader),
                                    talkerF,Long.valueOf(lid),"","");
                        }
                    }
                }
                if(scene==null){
                    // 纯文本走 newsendmsg（该通道只吃文本，塞 appmsg 会卡 status=1）
                    scene=XposedHelpers.newInstance(
                            XposedHelpers.findClass("com.tencent.mm.plugin.voip.model.y",HookState.loader),
                            talkerF,body,Integer.valueOf(1),Integer.valueOf(0));
                }
                if(!HookSender.queueOnMain(scene))throw new IllegalStateException("queue rejected");
                return lid;
            },out,done);
        });
    }

    /**
     * 「我看看喵」这类占位句专用：独立 id，不查 pending、不做引用卡片、不等打字延迟。
     * 只走白名单+当前账号校验，失败就静默（占位句不值得重试，也不该盖掉正式回复）。
     */
    static void deliverSay(final String id,final String talker,final String text){
        if(id.isEmpty()||talker.isEmpty()||text.isEmpty()||text.length()>200)return;
        // 300ms 的小延迟仍用主线程 loop 计时（只做个闹钟），发送本身在 sendJobs 上跑
        HookState.main.postDelayed(()->HookState.sendJobs.execute(()->{
            try{
                String account=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,account,talker))return;
                HookAck.sendWithRetry("占位",()->{
                    Object scene=XposedHelpers.newInstance(
                            XposedHelpers.findClass("com.tencent.mm.plugin.voip.model.y",HookState.loader),
                            talker,text,Integer.valueOf(1),Integer.valueOf(0));
                    if(!HookSender.queueOnMain(scene))throw new IllegalStateException("queue rejected");
                    return 0L;
                },null);
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: 占位句失败 "+t.getClass().getSimpleName());
            }
        }),300L);
    }

    static void putPending(String id,String account,String talker){
        Bundle item=new Bundle();
        item.putString("id",id);item.putString("account",account);item.putString("talker",talker);
        item.putLong("at",SystemClock.elapsedRealtime());
        synchronized(HookState.pending){
            HookState.pending.put(id,item);
            if(HookState.pending.size()>64)HookState.pending.remove(HookState.pending.keySet().iterator().next());
        }
    }

    /** 登记一条待回复条目：deliver(id) 靠它在 pending 里找回会话与账号，否则回复会被静默丢弃。 */
    /** 记下触发回复的那条消息，回复时用它构造引用卡片（按帧 id 精确绑定，talker 仅作兜底）。 */
    static void rememberTrigger(String id,String talker,String text,long sid,long created,
                                        boolean image,boolean voice,boolean emoji,boolean pat){
        try{
            // 只有文本/引用消息才值得引用：拍一拍在群里没有 svrId，图片/语音/表情的
            // refermsg type 与文本不同（3/34/47），统一按 1 写会显示错误，一律不引用。
            if(image||voice||emoji||pat){
                synchronized(HookState.lastTrigger){HookState.lastTrigger.remove(talker);}
                if(id!=null)synchronized(HookState.lastTriggerById){HookState.lastTriggerById.remove(id);}
                return;
            }
            String body=text==null?"":text;
            String from=talker;
            if(talker.endsWith("@chatroom")){
                int idx=body.indexOf(":\n");
                if(idx>0){
                    from=body.substring(0,idx).trim();
                    body=body.substring(idx+2);
                }else{
                    from="";
                }
            }
            String content=body;
            if(content.length()>150)content=content.substring(0,150);
            JSONObject lt=new JSONObject();
            lt.put("svr",String.valueOf(sid));
            lt.put("from",from);
            lt.put("name",from);
            lt.put("content",content);
            lt.put("ct",created/1000L);
            lt.put("at",System.currentTimeMillis());
            String json=lt.toString();
            if(id!=null&&!id.isEmpty()){
                synchronized(HookState.lastTriggerById){
                    HookState.lastTriggerById.put(id,json);
                    if(HookState.lastTriggerById.size()>64)HookState.lastTriggerById.remove(HookState.lastTriggerById.keySet().iterator().next());
                }
            }
            synchronized(HookState.lastTrigger){
                HookState.lastTrigger.put(talker,json);
                if(HookState.lastTrigger.size()>32)HookState.lastTrigger.remove(HookState.lastTrigger.keySet().iterator().next());
            }
        }catch(Throwable ignored){
        }
    }

    /** Handshake/heartbeat: also refreshes the cfg snapshot held by this process. */
    /** Reads the provisioned bridge secret; empty when neither copy is readable. */
    static String readToken(){
        for(String path:WechatHook.TOKEN_PATHS){
            try{
                File file=new File(path);
                if(!file.isFile()||!file.canRead())continue;
                FileInputStream in=new FileInputStream(file);
                try{
                    byte[] buf=new byte[256];
                    int n=in.read(buf);
                    if(n<=0)continue;
                    String text=new String(buf,0,n,"UTF-8").trim();
                    if(text.length()>=64)return text;
                }finally{try{in.close();}catch(IOException ignored){}}
            }catch(Throwable ignored){
            }
        }
        return "";
    }

    static String helloFrame(){
        try{
            JSONObject frame=new JSONObject();
            frame.put("t","hello");
            frame.put("tok",HookState.token);
            frame.put("state","微信入口已加载 · 已挂载 "+HookState.hooked.size()+" 个消息方法");
            frame.put("wxver",HookState.wxVersion);
            String nick=HookSelf.selfGlobalNick();
            if(!nick.isEmpty())frame.put("nick",nick);
            // 账号随握手带上，模块侧所有表情库数据都按它隔离
            String acct=HookSelf.selfWxid();
            if(!acct.isEmpty())frame.put("account",acct);
            return frame.toString();
        }catch(Exception e){
            XposedBridge.log("鲸鲸: 握手构造失败 "+e.getClass().getSimpleName());
            return null;
        }
    }

    static void register(){
        String f=helloFrame();
        if(f!=null)HookState.net.send(f);
    }

    static void closeQuietly(Socket socket){
        if(socket==null)return;
        try{socket.close();}catch(IOException ignored){}
    }
}
