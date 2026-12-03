package fun.sdansku.jingjing;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;

import java.util.List;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 各类消息的实际投递：文本、图片、语音、表情、拍一拍、撤回。
 *
 * 从 {@link WechatHook} 拆出来是因为它们共用同一套「排队 → 调微信接口 → 跟踪结果」，
 * 差别只在构造哪种消息；集中后加一种消息类型只动这里。
 * 每次投递都要过白名单与开关判断——这些是安全边界，不是可选校验。
 */
final class HookDeliver {
    /** 工具类不创建实例。 */
    private HookDeliver() {}

    /**
     * 第 2 层：撤回「我」在这个会话里 2 分钟内发的最后一条消息。
     * 只认 isSend=1 且 createTime 在 120s 内的行，所以不可能撤到别人的消息，也绕不过服务端时间窗。
     * 链路：message 表找 msgId → 存储 U1(talker,msgId) 取 e9 → modelsimple.d1(e9,"",ticket) → pp0.i1.e().g()
     */
    static void deliverRevokeLast(final String id,final String talker){
        HookState.sendJobs.execute(()->{
            JSONObject resp=new JSONObject();
            boolean ok=false; String state="";
            try{
                resp.put("t","revoke_result").put("id",id).put("talker",talker);
                Object db=HookState.wechatDb;
                if(db==null||talker==null||talker.isEmpty()||talker.indexOf('\'')>=0){
                    state="微信数据库尚未就绪";
                }else{
                    long msgId=0L, created=0L, svr=0L; int type=0;
                    android.database.Cursor c=null;
                    try{
                        c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                                // 只撤「说的话」：文本(1)和引用/文件(49)；表情(47)、图片(3)是附带的，不算
                                "SELECT msgId,createTime,msgSvrId,type FROM message WHERE talker=? AND isSend=1 AND type IN (1,49) ORDER BY msgId DESC LIMIT 1",
                                new String[]{talker});
                        if(c!=null&&c.moveToFirst()){msgId=c.getLong(0);created=c.getLong(1);svr=c.getLong(2);type=c.getInt(3);}
                    }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                    // createTime 有两种单位：微信自己写的行是秒，insertAppMsg 插的是毫秒，统一成秒
                    if(created>100000000000L)created/=1000L;
                    if(msgId<=0L){state="没有找到我发的消息";}
                    else if(Math.abs(System.currentTimeMillis()/1000L-created)>120L){
                        state="最后一条已经超过 2 分钟，撤不回了";
                    }else{
                        Object acc=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"v",
                                XposedHelpers.findClass("po3.c4",HookState.loader));
                        Object store=XposedHelpers.callMethod(acc,"Ij");
                        // 已发出的消息不在待发行里；微信自己的撤回 handler 用的是 ox0.k0.d1.n(talker,msgId)（静态字段 j0 的 n）
                        Object msg=null;
                        try{
                            Object j0=XposedHelpers.getStaticObjectField(XposedHelpers.findClass("ox0.k0",HookState.loader),"d1");
                            msg=XposedHelpers.callMethod(j0,"n",talker,Long.valueOf(msgId));
                        }catch(Throwable t){XposedBridge.log("鲸鲸: 撤回取消息失败 "+t.getClass().getSimpleName()+" "+t.getMessage());}
                        if(msg==null)msg=HookAck.findPendingMsg(store,msgId);   // 还没发出去的兜底
                        if(msg==null){state="消息对象取不到（msgId="+msgId+"）";}
                        else{
                            Object scene=XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.tencent.mm.modelsimple.d1",HookState.loader),msg,"","");
                            Object queue=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"e");
                            Object r=XposedHelpers.callMethod(queue,"g",scene);
                            ok=Boolean.TRUE.equals(r);
                            state=ok?"已请求撤回 msgId="+msgId+" svr="+svr+" type="+type:"微信拒绝了撤回请求";
                        }
                    }
                }
                resp.put("ok",ok).put("state",state);
                XposedBridge.log("鲸鲸: 撤回 "+(ok?"已提交":"失败")+" talker="+talker+" "+state);
            }catch(Throwable t){
                state="撤回异常 "+t.getClass().getSimpleName()+" "+t.getMessage();
                XposedBridge.log("鲸鲸: 撤回异常 "+t.getClass().getSimpleName()+" "+t.getMessage());
                try{resp.put("ok",false).put("state",state);}catch(Exception ignored){}
            }
            try{HookState.net.send(resp.toString());}catch(Exception ignored){}
        });
    }

    static void deliverImage(final String id,final String talker,final String b64,final boolean isRaw){
        if(id.isEmpty()||talker.isEmpty()||b64.isEmpty())return;
        HookState.sendJobs.execute(()->{
            String state="图片发送结果未知";
            boolean queued=false;
            try{
                String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,currentAccount,talker)){
                    XposedBridge.log("鲸鲸: 拒发图片(非白名单)");
                    return;
                }
                byte[] bytes=Base64.decode(b64,Base64.DEFAULT);
                if(bytes.length<2||(bytes[0]&0xFF)!=0xFF||(bytes[1]&0xFF)!=0xD8){
                    Bitmap bmp=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
                    if(bmp!=null){
                        ByteArrayOutputStream jb=new ByteArrayOutputStream();
                        bmp.compress(Bitmap.CompressFormat.JPEG,88,jb);
                        bmp.recycle();
                        bytes=jb.toByteArray();
                    }
                }
                File cacheDir=HookState.context.getCacheDir();
                File[] old=cacheDir.listFiles();
                long cutoff=System.currentTimeMillis()-3600_000L;
                if(old!=null)for(File f:old)if(f.getName().startsWith("jj_send_")&&f.lastModified()<cutoff)f.delete();
                File imgFile=new File(cacheDir,"jj_send_"+System.currentTimeMillis()+".jpg");
                try(java.io.FileOutputStream fos=new java.io.FileOutputStream(imgFile,false)){
                    fos.write(bytes);fos.flush();
                }
                final String imgPath=imgFile.getAbsolutePath();
                final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
                final Throwable[] errHolder=new Throwable[1];
                HookState.main.post(()->{
                    try{HookImageSend.sendImageToWechat(talker,imgPath,isRaw);}
                    catch(Throwable t){errHolder[0]=t;}
                    finally{latch.countDown();}
                });
                latch.await(8,TimeUnit.SECONDS);
                if(errHolder[0]!=null)throw errHolder[0];
                queued=true;
                state="已提交微信图片发送队列";
                XposedBridge.log("鲸鲸: 已提交发图 talker="+talker+" bytes="+bytes.length);
            }catch(Throwable t){
                state="图片发送失败: "+t.getClass().getSimpleName();
                XposedBridge.log("鲸鲸: 发图失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
            }
            try{
                JSONObject ack=new JSONObject();
                ack.put("t","sent");ack.put("id",id);ack.put("state",state);ack.put("queued",queued);
                HookState.net.send(ack.toString());
            }catch(Exception ignored){}
        });
    }

    static void deliverVoice(final String id,final String talker,final String pcmB64,final int rate,final int durMs){
        if(id.isEmpty()||talker.isEmpty()||pcmB64.isEmpty())return;
        HookState.sendJobs.execute(()->{
            String state="语音发送结果未知";
            boolean queued=false;
            try{
                String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,currentAccount,talker))return;
                byte[] pcm=Base64.decode(pcmB64,Base64.DEFAULT);
                byte[] silk=HookMedia.encodePcmToSilk(pcm,rate<=0?24000:rate);
                if(silk==null||silk.length<16)throw new IOException("SILK encode empty");
                File amrFile=new File(HookState.context.getCacheDir(),"jj_voice_"+System.currentTimeMillis()+".amr");
                try(java.io.FileOutputStream fos=new java.io.FileOutputStream(amrFile,false)){
                    fos.write(silk);fos.flush();
                }
                Class<?> d1Cls=XposedHelpers.findClass("f71.d1",HookState.loader);
                Class<?> oCls=XposedHelpers.findClass("f71.o",HookState.loader);
                String wxFile=(String)XposedHelpers.callStaticMethod(d1Cls,"s",talker,amrFile.getAbsolutePath(),Math.max(1000,durMs));
                if(wxFile==null||wxFile.isEmpty())throw new IOException("f71.d1.s null");
                Object scene=XposedHelpers.newInstance(oCls,wxFile,0);
                Object queue=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"e");
                Object r=XposedHelpers.callMethod(queue,"g",scene);
                queued=Boolean.TRUE.equals(r);
                state=queued?"已提交微信语音发送队列":"微信语音队列未确认";
                XposedBridge.log("鲸鲸: 已提交发语音 talker="+talker+" ms="+durMs+" queued="+queued);
            }catch(Throwable t){
                state="语音发送失败: "+t.getClass().getSimpleName();
                XposedBridge.log("鲸鲸: 发语音失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
            }
            try{
                JSONObject ack=new JSONObject();
                ack.put("t","sent");ack.put("id",id);ack.put("state",state);ack.put("queued",queued);
                HookState.net.send(ack.toString());
            }catch(Exception ignored){}
        });
    }

    /** Sends a saved emoji by md5 via s0.Fj -> q72.h.W (WeChat 8.0.79). */
    static void deliverEmoji(final String id,final String talker,final String md5){
        if(id.isEmpty()||talker.isEmpty()||md5.isEmpty())return;
        HookState.sendJobs.execute(()->{
            String state="表情发送结果未知";
            boolean queued=false;
            try{
                String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,currentAccount,talker))return;
                final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
                final boolean[] okHolder=new boolean[1];
                final Throwable[] errHolder=new Throwable[1];
                HookState.main.post(()->{
                    try{
                        Object svc=XposedHelpers.callStaticMethod(XposedHelpers.findClass("ni5.n0",HookState.loader),
                                "c",XposedHelpers.findClass("com.tencent.mm.feature.emoji.api.z5",HookState.loader));
                        if(svc==null)throw new NullPointerException("emoji service null");
                        Object r=XposedHelpers.callMethod(svc,"Fj",HookState.context,talker,md5);
                        okHolder[0]=Boolean.TRUE.equals(r);
                    }catch(Throwable t){errHolder[0]=t;}
                    finally{latch.countDown();}
                });
                latch.await(6,TimeUnit.SECONDS);
                if(errHolder[0]!=null)throw errHolder[0];
                queued=okHolder[0];
                state=queued?"已提交微信表情发送":"表情发送被拒（md5 可能不在收藏库）";
                XposedBridge.log("鲸鲸: 发表情 md5="+md5+" ok="+queued);
            }catch(Throwable t){
                state="表情发送失败: "+t.getClass().getSimpleName();
                XposedBridge.log("鲸鲸: 发表情失败 "+t.getClass().getSimpleName()+" "+t.getMessage());
            }
            try{
                JSONObject ack=new JSONObject();
                ack.put("t","sent");ack.put("id",id);ack.put("state",state);ack.put("queued",queued);
                HookState.net.send(ack.toString());
            }catch(Exception ignored){}
        });
    }

    static void deliverPat(final String id,final String talker,final String user){
        if(id.isEmpty()||talker.isEmpty())return;
        HookState.sendJobs.execute(()->{
            String state="回拍结果未知";
            boolean queued=false;
            try{
                String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,currentAccount,talker))return;
                String target=user==null||user.isEmpty()?talker:user;
                // 实测：拍一拍的回包来两次——第 1 次是发送确认（~0.6s），第 2 次（~10s 后）
                // 才是服务器把「拍了拍」推回会话、界面真正画出来的那一下。等满两次再放行，顺序才对。
                java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(2);
                HookState.patAckLatch=latch;
                HookPatSend.sendPatNow(talker,target,true);
                long deadline=System.currentTimeMillis()+12000L;
                while(latch.getCount()>0 && System.currentTimeMillis()<deadline){
                    try{latch.await(500,TimeUnit.MILLISECONDS);}catch(InterruptedException ignored){break;}
                }
                long left=latch.getCount();
                if(HookState.patAckLatch==latch)HookState.patAckLatch=null;
                queued=true;
                state=left==0?"已拍（已同步到会话）":(left==1?"已拍（服务器已确认，同步中）":"已提交回拍");
            }catch(Throwable t){
                state="回拍失败: "+t.getClass().getSimpleName();
            }
            try{
                JSONObject ack=new JSONObject();
                ack.put("t","sent");ack.put("id",id);ack.put("state",state);ack.put("queued",queued);
                HookState.net.send(ack.toString());
            }catch(Exception ignored){}
        });
    }

    /**
     * 第 2 层：原生 @人。
     * 真机实测格式（8.0.79）：content = "@昵称\u2005正文"；msgsource 存在 message.lvbuffer，
     * 里面 <atuserlist><![CDATA[wxid]]></atuserlist> 让服务器发提醒，<inlenlist> 让客户端画高亮。
     * 做法：先让微信自己的文本 NetScene 把行插进去（status=1），入队前把 lvbuffer 补上，再入队——
     * doScene 会从库里重读，所以补在入队之前就生效。
     */
    static void deliverAt(final String id,final String talker,final String user,final String text){
        if(id.isEmpty()||talker.isEmpty()||user==null||!user.matches("[A-Za-z0-9_@.\\-]{3,64}")){
            HookAck.sendAck(id,false,"发送失败: bad_args");
            return;
        }
        HookState.sendJobs.execute(()->{
            String state=""; boolean ok=false;
            try{
                String currentAccount=HookState.context.getSharedPreferences("com.tencent.mm_preferences",Context.MODE_PRIVATE)
                        .getString("login_weixin_username","");
                if(!WechatHook.allowHit(HookState.allowed,currentAccount,talker)){HookAck.sendAck(id,false,"不在白名单");return;}
                final String body=text==null?"":text.trim();
                if(body.length()>1500){HookAck.sendAck(id,false,"太长");return;}
                java.util.Map<String,String> names=HookQuery.nicknamesOf(HookState.wechatDb,new String[]{user});
                final String nick=names.get(user)==null?user:names.get(user);
                final String content="@"+nick+"\u2005"+body;
                // 全部留在本线程（sendJobs）：建 scene、等新行落库（latestSentTextMsgIdAfter 自带 80ms×6 轮询）、
                // 补 msgsource、store.ud 都是 DB/store 操作；只有最后 queue.g(scene) 回主线程。
                long before=HookAck.maxSentTextMsgId(talker);
                Object scene=XposedHelpers.newInstance(
                        XposedHelpers.findClass("com.tencent.mm.plugin.voip.model.y",HookState.loader),
                        talker,content,Integer.valueOf(1),Integer.valueOf(0));
                long msgId=HookAck.latestSentTextMsgIdAfter(talker,before);
                if(msgId<=0){state="没找到刚插入的行";}
                else{
                    Object acc=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"v",
                            XposedHelpers.findClass("po3.c4",HookState.loader));
                    Object store=XposedHelpers.callMethod(acc,"Ij");
                    Object msg=HookAck.findPendingMsg(store,msgId);
                    if(msg==null){state="消息对象取不到 msgId="+msgId;}
                    else{
                        int inlen=("@"+nick+"\u2005").length();
                        String xml="<msgsource>\n\t<atuserlist><![CDATA["+user+"]]></atuserlist>\n"
                                +"\t<alnode>\n\t\t<cf>5</cf>\n\t\t<inlenlist>"+inlen+"</inlenlist>\n\t</alnode>\n"
                                +"\t<silence>1</silence>\n</msgsource>";
                        XposedHelpers.callMethod(msg,"s3",xml);
                        XposedHelpers.callMethod(store,"ud",Long.valueOf(msgId),msg,Boolean.TRUE);
                        ok=HookSender.queueOnMain(scene);
                        state=ok?"已提交 @ msgId="+msgId+" nick="+nick:"微信拒绝了";
                    }
                }
            }catch(Throwable t){
                state="发送失败: "+t.getClass().getSimpleName()+" "+t.getMessage();
            }
            XposedBridge.log("鲸鲸: 原生@ "+(ok?"已提交":"失败")+" talker="+talker+" user="+user+" "+state);
            HookAck.sendAck(id,ok,state);
        });
    }
}
