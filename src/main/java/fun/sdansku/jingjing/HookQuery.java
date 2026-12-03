package fun.sdansku.jingjing;

import android.database.Cursor;

import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 只读查询与文本工具：会话历史、联系人昵称、XML 片段抽取与转义。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块全部是「读数据库、拼字符串」，
 * 不改任何钩子状态；拆开后改查询字段或输出格式只需动这里。
 * 所有入参来自外部（帧数据、命令），因此都要校验与截断。
 */
final class HookQuery {
    /** 工具类不创建实例。 */
    private HookQuery() {}

    /**
     * 模块侧的 chat_history / room_members 工具要查库，这里同步查完立刻回一帧 db_result。
     * 只读：只允许两种固定查询，不接受任意 SQL；只查白名单会话（由模块侧校验后传进来）。
     * 回包：{t:"db_result", req, kind, ok, items:[...], err}
     */
    static void answerDbQuery(JSONObject o){
        final String req=o.optString("req","");
        final String kind=o.optString("kind","");
        final String talker=o.optString("talker","");
        final String keyword=o.optString("keyword","");
        int limitRaw=o.optInt("limit",20);
        if(limitRaw<1)limitRaw=1; if(limitRaw>50)limitRaw=50;
        final int limit=limitRaw;
        HookState.sendJobs.execute(()->{
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","db_result").put("req",req).put("kind",kind);
                Object db=HookState.wechatDb;
                if(db==null){resp.put("ok",false).put("err","微信数据库尚未就绪");HookState.net.send(resp.toString());return;}
                if(talker==null||talker.isEmpty()||talker.length()>80||talker.indexOf('\'')>=0){
                    resp.put("ok",false).put("err","bad_talker");HookState.net.send(resp.toString());return;
                }
                String likeRaw=keyword==null?"":keyword.trim();
                if(likeRaw.length()>60||likeRaw.indexOf('\'')>=0||likeRaw.indexOf('%')>=0)likeRaw="";
                final String like=likeRaw;
                JSONArray items=new JSONArray();
                if("history".equals(kind)){
                    // 文本类消息：1=文本 3=图片 34=语音 47=表情 49=引用/文件/链接等 appmsg；只取文本与引用，其余只记类型
                    // 注意 message.talker 在这一版是「会话 id」，不是发送者：
                    //   单聊 talker=对方 wxid；群聊 talker=群 id(@chatroom)，真正的发送者在 content 的 "wxid:\n" 前缀里。
                    // 所以这里分别回 conv（会话）与 from（发送者），别再拿 talker 冒充 sender。
                    String sql="SELECT type,content,isSend,createTime,msgSvrId,talker FROM message WHERE talker=?"
                            +(like.isEmpty()?"":" AND content LIKE ?")
                            +" ORDER BY createTime DESC LIMIT "+limit;
                    String[] args=like.isEmpty()?new String[]{talker}:new String[]{talker,"%"+like+"%"};
                    boolean isRoom=talker.endsWith("@chatroom");
                    android.database.Cursor c=null;
                    try{
                        c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",sql,args);
                        while(c!=null&&c.moveToNext()){
                            int ty=c.getInt(0);
                            String content=safeStr(c.getString(1));
                            boolean isSelf=c.getInt(2)!=0;
                            String text;
                            boolean isText=(ty==1);
                            // 群聊正文前面带着「发送者:\n」，解析出来才是真正的说话人（和 capture() 同一做法）
                            String rowFrom=null;
                            if(isRoom&&!isSelf&&content!=null){
                                int sp=content.indexOf(":\n");
                                if(sp>0&&sp<128){
                                    String cand=content.substring(0,sp);
                                    // 只认 wxid / @chatroom / 微信号这类 id 形态，避免把正文里的冒号误当发送者前缀
                                    if(cand.matches("[A-Za-z0-9_@.\\-]{3,64}")&&cand.indexOf(' ')<0){
                                        rowFrom=cand;
                                        content=content.substring(sp+2);
                                    }
                                }
                            }
                            if(isText)text=content;
                            else if(ty==49){
                                // 群里 appmsg 大多是链接/文件/引用；只标类型不解析，避免把 XML 塞给模型
                                text="[链接/文件/引用消息]";
                            }else if(ty==3)text="[图片]";
                            else if(ty==34)text="[语音]";
                            else if(ty==47)text="[表情]";
                            else continue;
                            if(text.length()>400)text=text.substring(0,400)+"…";
                            JSONObject it=new JSONObject();
                            it.put("t",c.getLong(3));          // createTime（秒）
                            it.put("me",isSelf);
                            it.put("text",text);
                            it.put("conv",safeStr(c.getString(5)));       // 会话 id
                            // from：群里是真实发送者，单聊/自己发的留空（消费端按会话显示）
                            it.put("from",rowFrom==null?"":rowFrom);
                            items.put(it);
                        }
                    }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                }else if("members".equals(kind)){
                    if(!talker.endsWith("@chatroom")){resp.put("ok",false).put("err","not_a_group");HookState.net.send(resp.toString());return;}
                    // chatroom 表的 memberlist 是 "wxid;wxid;..."，再逐个查 rcontact 拿昵称（备注优先）
                    String list="";
                    android.database.Cursor c=null;
                    try{
                        c=(android.database.Cursor)XposedHelpers.callMethod(db,"E","chatroom",
                                new String[]{"memberlist"},"chatroomname=?",new String[]{talker},null,null,null);
                        if(c!=null&&c.moveToFirst())list=safeStr(c.getString(0));
                    }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
                    if(list.isEmpty()){resp.put("ok",false).put("err","empty_or_unknown_room");HookState.net.send(resp.toString());return;}
                    String[] ids=list.split(";");
                    Map<String,String> names=nicknamesOf(db,ids);
                    for(String id:ids){
                        String wxid=safeStr(id);
                        if(wxid.isEmpty())continue;
                        String nick=names.get(wxid);
                        if(nick==null)nick=wxid;
                        if(!like.isEmpty()&&!nick.toLowerCase(java.util.Locale.ROOT).contains(like.toLowerCase(java.util.Locale.ROOT))
                                &&!wxid.toLowerCase(java.util.Locale.ROOT).contains(like.toLowerCase(java.util.Locale.ROOT)))continue;
                        JSONObject it=new JSONObject();
                        it.put("wxid",wxid);
                        it.put("nick",nick);
                        items.put(it);
                        if(items.length()>=500)break;
                    }
                }else{
                    resp.put("ok",false).put("err","unknown_kind");HookState.net.send(resp.toString());return;
                }
                resp.put("ok",true).put("items",items);
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: db_query 失败 "+kind+" "+t.getClass().getSimpleName()+" "+t.getMessage());
                try{resp.put("ok",false).put("err",t.getClass().getSimpleName());HookState.net.send(resp.toString());}catch(Exception ignored){}
            }
        });
    }

    /** 从 rcontact 查昵称：备注 > 昵称 > wxid。查不到就退回 wxid，不影响发送。 */
    static String contactName(String wxid){
        if(wxid==null||wxid.isEmpty())return "";
        if(!wxid.startsWith("wxid_"))return wxid;
        Object db=HookState.wechatDb;
        if(db==null)return wxid;
        android.database.Cursor c=null;
        try{
            String w=wxid.replace("'","''");
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT conRemark,nickname FROM rcontact WHERE username='"+w+"' LIMIT 1",
                    new String[0]);
            if(c!=null&&c.moveToNext()){
                String r=c.getString(0),n=c.getString(1);
                if(r!=null&&!r.trim().isEmpty())return r.trim();
                if(n!=null&&!n.trim().isEmpty())return n.trim();
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        return wxid;
    }

    /**
     * 收到文件（appmsg type=6）：按 title 去 MicroMsg/<hash>/attachment/ 找同名文件，
     * 解析成给模型看的正文。找不到（还没下载）就老实说，不编。
     */
    /** 探测 appattach 表：未下载文件也能从库里拿到 cdnurl / aeskey 等下载线索。 */
    static void probeAppAttach(String title){
        try{
            Object db=HookState.wechatDb;
            if(db==null){XposedBridge.log("鲸鲸: attach_probe 无 DB 句柄");return;}
            android.database.Cursor c=null;
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT name FROM sqlite_master WHERE type='table' AND lower(name) LIKE '%attach%'",new String[0]);
                StringBuilder sb=new StringBuilder("鲸鲸: attach_tables ");
                while(c!=null&&c.moveToNext()) sb.append(c.getString(0)).append(',');
                XposedBridge.log(sb.toString());
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t","PRAGMA table_info(appattach)",new String[0]);
                StringBuilder sb=new StringBuilder("鲸鲸: attach_cols ");
                while(c!=null&&c.moveToNext()) sb.append(c.getString(1)).append(',');
                XposedBridge.log(sb.toString());
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT mediaId,mediaSvrId,type,totalLen,status,fileFullPath,fullXml,isUseCdn,signature,fakeAeskey FROM appattach WHERE fullXml LIKE ? ORDER BY createTime DESC LIMIT 1",
                        new String[]{"%"+title+"%"});
                if(c!=null&&c.moveToNext()){
                    String[] cols=c.getColumnNames();
                    StringBuilder sb=new StringBuilder("鲸鲸: attach_row");
                    for(int i=0;i<cols.length;i++){
                        String v;
                        try{ v=c.getString(i); }catch(Throwable t){ v="?"; }
                        if(v==null)continue;
                        if("fullXml".equals(cols[i])){
                            sb.append(" fullXmlLen=").append(v.length());
                            continue;
                        }
                        if(v.length()>80)v=v.substring(0,80)+"…";
                        sb.append(" ").append(cols[i]).append("=").append(v);
                    }
                    XposedBridge.log(sb.toString());
                    String xml=c.getString(c.getColumnIndex("fullXml"));
                    if(xml!=null&&!xml.isEmpty()){
                        String lower=xml.replace("\n"," ");
                        int cut=Math.min(700,lower.length());
                        if(HookState.diag)XposedBridge.log("鲸鲸: attach_xml "+lower.substring(0,cut));
                    }
                }else{
                    if(HookState.diag)XposedBridge.log("鲸鲸: attach_row 无记录 title="+title);
                    android.database.Cursor n=null;
                    try{
                        n=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                                "SELECT COUNT(*) FROM appattach",new String[0]);
                        if(n!=null&&n.moveToNext())XposedBridge.log("鲸鲸: attach_count="+n.getInt(0));
                    }finally{if(n!=null)try{n.close();}catch(Throwable ignored){}}
                    android.database.Cursor r=null;
                    try{
                        r=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                                "SELECT mediaId,type,status,totalLen,substr(fullXml,1,160) FROM appattach ORDER BY createTime DESC LIMIT 3",
                                new String[0]);
                        while(r!=null&&r.moveToNext()){
                            XposedBridge.log("鲸鲸: attach_last mid="+r.getString(0)+" type="+r.getInt(1)
                                    +" status="+r.getInt(2)+" len="+r.getLong(3)
                                    +" xml="+String.valueOf(r.getString(4)).replace('\n',' '));
                        }
                    }finally{if(r!=null)try{r.close();}catch(Throwable ignored){}}
                }
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        }catch(Throwable t){XposedBridge.log("鲸鲸: attach_probe fail "+t.getClass().getSimpleName());}
    }

    static String readDocument(String xml){
        String title=xmlTag(xml,"title");
        if(title==null||title.trim().isEmpty())return "[文件：未命名]";
        title=title.trim();
        try{
            File mmRoot=new File(HookState.context.getFilesDir().getParentFile(),"MicroMsg");
            File[] accounts=mmRoot.listFiles();
            File hit=null; long best=0L;
            if(accounts!=null){
                for(File acc:accounts){
                    if(!acc.isDirectory()||!new File(acc,"EnMicroMsg.db").exists())continue;
                    File[] fs=new File(acc,"attachment").listFiles();
                    if(fs==null)continue;
                    for(File f:fs){
                        String n=f.getName();
                        boolean match=n.equals(title)||n.startsWith(title+".");
                        if(match&&f.length()>0&&f.lastModified()>best){hit=f;best=f.lastModified();}
                    }
                }
            }
            if(hit==null){
                long[] stamp={0L};
                for(java.io.File root:extraRoots()){
                    java.io.File found=searchByName(root,title,0,null,stamp);
                    if(found!=null&&found.length()>0){hit=found;break;}
                }
                if(hit!=null)XposedBridge.log("鲸鲸: 从另存目录读 "+hit.getAbsolutePath());
            }
            if(hit==null){
                if(HookState.diag)XposedBridge.log("鲸鲸: 文件未下载 title="+title);
                probeAppAttach(title);
                return "[文件："+title+"（我还没拿到文件本体。请在微信里长按该文件→保存到手机，"
                        + "或点开后用右上角保存，保存后再让我读）]";
            }
            if(hit.length()>20L*1024*1024){
                XposedBridge.log("鲸鲸: 文件过大 "+hit.length()+" title="+title);
                return "[文件："+title+"（超过 20MB，读不了）]";
            }
            byte[] raw=new byte[(int)hit.length()];
            try(FileInputStream in=new FileInputStream(hit)){
                int off=0;while(off<raw.length){int r=in.read(raw,off,raw.length-off);if(r<0)break;off+=r;}
            }
            // 顺带把原文件通过桥传给模块落盘（限 8MB），这样模型能自己下载/读取/修改别人发的文件
            if(raw.length>0&&raw.length<=8*1024*1024){
                try{
                    String b64=android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
                    org.json.JSONObject ff=new org.json.JSONObject();
                    ff.put("t","file"); ff.put("name",title); ff.put("b64",b64);
                    if(HookState.net.connected)HookState.net.send(ff.toString());
                    if(HookState.diag)XposedBridge.log("鲸鲸: 文件已回传模块 title="+title+" bytes="+raw.length);
                }catch(Throwable ignored){}
            }
            String out=DocTools.read(raw,title,6000);
            if(HookState.diag)XposedBridge.log("鲸鲸: 文件已解析 title="+title+" bytes="+raw.length+" out="+out.length());
            return out;
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 文件解析失败 "+t.getClass().getSimpleName());
            return "[文件："+title+"（解析失败：" + t.getClass().getSimpleName() + "）]";
        }
    }

    /** 按文件名在 attachment 找已下载文件并读字节；找不到返回 null。 */
    /** 用户另存/下载的常见目录：微信私有 attachment 之外再扫一圈。 */
    private static java.io.File[] extraRoots(){
        return new java.io.File[]{
                new java.io.File("/sdcard/Download/WeiXin"),
                new java.io.File("/sdcard/Download"),
                new java.io.File("/sdcard/Documents"),
                new java.io.File("/sdcard/tencent/MicroMsg/Download"),
                new java.io.File("/sdcard/Android/data/com.tencent.mm/MicroMsg/Download")
        };
    }

    /** 按文件名在给定目录里找最新的一份（深度 3）。 */
    private static java.io.File searchByName(java.io.File dir,String title,int depth,java.io.File best,long[] stamp){
        if(dir==null||depth>3||!dir.isDirectory())return best;
        java.io.File[] fs=dir.listFiles();
        if(fs==null)return best;
        for(java.io.File f:fs){
            try{
                if(f.isDirectory()){
                    best=searchByName(f,title,depth+1,best,stamp);
                }else{
                    String n=f.getName();
                    if((n.equals(title)||n.startsWith(title+".")||n.contains(title))
                            &&f.length()>0&&f.lastModified()>stamp[0]){
                        best=f;stamp[0]=f.lastModified();
                    }
                }
            }catch(Throwable ignored){}
            if(best!=null&&depth==0)break;
        }
        return best;
    }

    /** 探测：列出最近 15 分钟内落盘的文件，确认微信把收到的文件下载到了哪。 */
    static void probeRecentFiles(String title){
        try{
            long since=System.currentTimeMillis()-15*60*1000L;
            java.util.List<String> hits=new java.util.ArrayList<>();
            java.io.File[] roots=new java.io.File[]{
                    new java.io.File(HookState.context.getFilesDir().getParentFile(),"MicroMsg"),
                    new java.io.File("/sdcard/Android/data/com.tencent.mm"),
                    new java.io.File("/sdcard/tencent/MicroMsg"),
                    new java.io.File("/sdcard/Download")
            };
            for(java.io.File r:roots) walkRecent(r,since,hits,0);
            StringBuilder sb=new StringBuilder("鲸鲸: recent_files n="+hits.size()+" title="+title);
            for(int i=0;i<hits.size()&&i<8;i++) sb.append(" | ").append(hits.get(i));
            XposedBridge.log(sb.toString());
        }catch(Throwable t){
            if(HookState.diag)XposedBridge.log("鲸鲸: recent_files fail "+t.getClass().getSimpleName());
        }
    }

    private static void walkRecent(java.io.File dir,long since,java.util.List<String> hits,int depth){
        if(dir==null||depth>4||!dir.isDirectory())return;
        java.io.File[] fs=dir.listFiles();
        if(fs==null)return;
        for(java.io.File f:fs){
            if(hits.size()>=8)return;
            try{
                if(f.isDirectory()){ walkRecent(f,since,hits,depth+1); }
                else if(f.length()>0&&f.lastModified()>=since){
                    hits.add(f.getAbsolutePath()+"("+f.length()+")");
                }
            }catch(Throwable ignored){}
        }
    }

    static byte[] findAttachment(String title){
        try{
            if(title==null||title.trim().isEmpty())return null;
            title=title.trim();
            File mmRoot=new File(HookState.context.getFilesDir().getParentFile(),"MicroMsg");
            File[] accounts=mmRoot.listFiles();
            File hit=null; long best=0L;
            if(accounts!=null)for(File acc:accounts){
                if(!acc.isDirectory()||!new File(acc,"EnMicroMsg.db").exists())continue;
                File[] fs=new File(acc,"attachment").listFiles();
                if(fs==null)continue;
                for(File f:fs){
                    String n=f.getName();
                    boolean match=n.equals(title)||n.startsWith(title+".")||n.contains(title);
                    if(match&&f.length()>0&&f.lastModified()>best){hit=f;best=f.lastModified();}
                }
            }
            if(hit==null){
                long[] stamp={0L};
                for(java.io.File root:extraRoots()){
                    java.io.File found=searchByName(root,title,0,null,stamp);
                    if(found!=null&&found.length()>0&&found.length()<=20L*1024*1024){hit=found;break;}
                }
                if(hit!=null)XposedBridge.log("鲸鲸: 从另存目录取到 "+hit.getAbsolutePath());
            }
            if(hit==null){
                probeRecentFiles(title);
                return null;
            }
            if(hit.length()>20L*1024*1024)return null;
            byte[] raw=new byte[(int)hit.length()];
            try(FileInputStream in=new FileInputStream(hit)){int off=0;while(off<raw.length){int r=in.read(raw,off,raw.length-off);if(r<0)break;off+=r;}}
            return raw;
        }catch(Throwable t){return null;}
    }

    /** fetch_file 回包：按名字取文件字节，通过桥回传模块（限 8MB）。 */
    static void deliverByName(String req,String name){
        try{
            byte[] raw=findAttachment(name);
            org.json.JSONObject ff=new org.json.JSONObject();
            ff.put("t","file"); ff.put("req",req==null?"":req); ff.put("name",name==null?"":name);
            if(raw!=null&&raw.length>0&&raw.length<=8*1024*1024){
                ff.put("b64",android.util.Base64.encodeToString(raw,android.util.Base64.NO_WRAP));
            }else{
                ff.put("b64","");
            }
            if(HookState.net.connected)HookState.net.send(ff.toString());
            XposedBridge.log("鲸鲸: fetch_file "+name+" bytes="+(raw==null?0:raw.length));
        }catch(Throwable ignored){}
    }

    static String xmlEsc(String v){
        if(v==null)return "";
        return v.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
                .replace("\"","&quot;").replace("'","&apos;");
    }

    /** 临时诊断：把最近几条消息的 type/talker/content 头部打出来，确认拍一拍在库里长什么样。 */
    static void dumpRecentMessages(String tag){
        try{
            Object db=HookState.wechatDb;
            if(db==null){
                XposedBridge.log("鲸鲸: DBG "+tag+" 无 DB 句柄");
                return;
            }
            android.database.Cursor c=null;
            try{
                c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                        "SELECT msgId,type,talker,substr(content,1,100) FROM message"
                                +" ORDER BY msgId DESC LIMIT 6",
                        new String[0]);
                while(c!=null&&c.moveToNext()){
                    String head=c.getString(3);
                    if(head!=null) head=head.replace('\n',' ');
                    XposedBridge.log("鲸鲸: DBG "+tag+" msgId="+c.getLong(0)+" type="+c.getInt(1)
                            +" talker="+c.getString(2)+" head="+head);
                }
            }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: DBG "+tag+" 查询失败 "+t.getClass().getSimpleName());
        }
    }

    static String xmlTag(String xml,String tag){
        if(xml==null)return "";
        String open="<"+tag+">";
        int s=xml.indexOf(open);
        if(s<0)return "";
        s+=open.length();
        int e=xml.indexOf("</"+tag+">",s);
        if(e<0)return "";
        String v=xml.substring(s,e).trim();
        if(v.startsWith("<![CDATA[")&&v.endsWith("]]>"))v=v.substring(9,v.length()-3);
        return v.trim();
    }

    static String safeStr(String s){return s==null?"":s.trim();}

    /** 批量取昵称：备注 > 昵称。一次 IN 查询，避免几百人时打几百次库。 */
    static Map<String,String> nicknamesOf(Object db,String[] ids){
        Map<String,String> out=new HashMap<>();
        if(db==null||ids==null||ids.length==0)return out;
        StringBuilder in=new StringBuilder();
        java.util.List<String> args=new java.util.ArrayList<>();
        int n=0;
        for(String id:ids){
            String w=safeStr(id);
            if(w.isEmpty()||w.indexOf('\'')>=0)continue;
            if(in.length()>0)in.append(',');
            in.append('?');args.add(w);n++;
            if(n>=400)break;
        }
        if(n==0)return out;
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"t",
                    "SELECT username,conRemark,nickname FROM rcontact WHERE username IN ("+in+")",args.toArray(new String[0]));
            while(c!=null&&c.moveToNext()){
                String u=safeStr(c.getString(0)),remark=safeStr(c.getString(1)),nick=safeStr(c.getString(2));
                String shown=!remark.isEmpty()?remark:(!nick.isEmpty()?nick:u);
                if(!u.isEmpty())out.put(u,shown);
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        return out;
    }
}
