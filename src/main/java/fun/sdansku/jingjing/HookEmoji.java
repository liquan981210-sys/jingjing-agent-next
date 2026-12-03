package fun.sdansku.jingjing;

import android.util.Log;

import org.json.JSONObject;

import de.robv.android.xposed.XposedHelpers;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;

/**
 * 表情收发：按 md5 在微信目录里找原图、下载缺失的表情、把表情字节交给发送链路。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块只处理「表情字节怎么来、怎么送」，
 * 与 Xposed 钩子注册、消息捕获互不相干；拆开后改表情格式只需动这里。
 * 依赖的解密与格式判定仍留在钩子类，通过包级方法调用。
 */
final class HookEmoji {
    /** 工具类不创建实例。 */
    private HookEmoji() {}

    /** 本地无文件时直接查 EmojiInfo 表的 cdnUrl/encrypturl/aeskey 重下并解密（不依赖微信对象反射）。 */
    static byte[] downloadEmoji(String md5){
        Object db=HookState.wechatDb;
        if(db==null)return null;
        String url="";
        String aes="";
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                    new String[]{"cdnUrl","encrypturl","thumbUrl","aeskey"},
                    "md5=?",new String[]{md5},null,null,null);
            if(c!=null&&c.moveToNext()){
                String cdn=c.getString(0);
                String enc=c.getString(1);
                String th=c.getString(2);
                aes=c.getString(3)==null?"":c.getString(3);
                if(cdn!=null&&cdn.trim().startsWith("http"))url=cdn.trim();
                else if(enc!=null&&enc.trim().startsWith("http"))url=enc.trim();
                else if(th!=null&&th.trim().startsWith("http"))url=th.trim();
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        if(url.isEmpty())return null;
        try{
            java.net.HttpURLConnection conn=(java.net.HttpURLConnection)new java.net.URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent","MicroMessenger/8.0.79");
            byte[] data;
            java.io.InputStream in=conn.getInputStream();
            try{
                java.io.ByteArrayOutputStream bos=new java.io.ByteArrayOutputStream();
                byte[] buf=new byte[8192];
                int r;
                while((r=in.read(buf))>0){
                    if(bos.size()+r>1536*1024)return null;
                    bos.write(buf,0,r);
                }
                data=bos.toByteArray();
            }finally{
                try{in.close();}catch(Throwable ignored){}
                conn.disconnect();
            }
            if(data.length<16)return null;
            if(!HookMedia.isImageBytes(data)&&!HookXml.isWxam(data)&&aes!=null&&aes.trim().length()>=16){
                String cleanAes=aes.trim();
                byte[][] keys=new byte[2][];
                keys[0]=HookMedia.hex2bytes(cleanAes);
                try{keys[1]=cleanAes.substring(0,16).getBytes("UTF-8");}catch(Throwable ignored){}
                for(byte[] kb:keys){
                    if(kb==null||(kb.length!=16&&kb.length!=32))continue;
                    try{
                        javax.crypto.Cipher c1=javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding");
                        c1.init(javax.crypto.Cipher.DECRYPT_MODE,new javax.crypto.spec.SecretKeySpec(kb,"AES"));
                        byte[] p=c1.doFinal(data);
                        if(HookMedia.isImageBytes(p)||HookXml.isWxam(p)){data=p;break;}
                    }catch(Throwable ignored){
                        try{
                            int len16=(data.length/16)*16;
                            if(len16>=16){
                                javax.crypto.Cipher c2=javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
                                c2.init(javax.crypto.Cipher.DECRYPT_MODE,new javax.crypto.spec.SecretKeySpec(kb,"AES"));
                                byte[] p2=c2.doFinal(data,0,len16);
                                if(HookMedia.isImageBytes(p2)||HookXml.isWxam(p2)){data=p2;break;}
                            }
                        }catch(Throwable ignored2){}
                    }
                }
            }
            data=HookMedia.maybeWxamToGif(data);
            return HookMedia.isImageBytes(data)?data:null;
        }catch(Throwable t){
            return null;
        }
    }

    /**
     * 把某个 md5 的收藏表情原图读出来（base64），给模块侧生成缩略图和打标用。
     *
     * 取图顺序（本次修正后）：
     *   1) 微信内置解码器 ni5.n0.c(c72.t).yj().E(emojiInfo) —— 直接把磁盘上的加密容器还原成明文图；
     *   2) 解码器拿不到（子服务没起、签名变了、返回空）再回落读磁盘 emoji 目录；
     *   3) 文件确实是 0x91 0x92 加密容器且解码器仍然失败，才如实报 encrypted_on_disk。
     * 只有「真能解码的图片字节」才回 ok=true：加密容器不冒充图片，免得打标把乱码当图。
     */
    static void deliverEmojiBlob(final String req,final String md5){
        HookState.imageJobs.execute(()->{
            JSONObject resp=new JSONObject();
            try{
                resp.put("t","emoji_blob");resp.put("req",req);resp.put("md5",md5);
                if(md5==null||md5.isEmpty()||md5.length()>64){resp.put("ok",false);resp.put("err","bad_md5");HookState.net.send(resp.toString());return;}
                final String key=md5.trim().toLowerCase(java.util.Locale.ROOT);
                if(!key.matches("[0-9a-f]{32}")){resp.put("ok",false);resp.put("err","bad_md5");HookState.net.send(resp.toString());return;}
                resp.put("md5",key);

                byte[] plain=null;
                String decodeErr="";
                // 1) 微信自己的解码器
                try{plain=HookMedia.decodeByWechat(key);}
                catch(Throwable t){decodeErr=t.getClass().getSimpleName();}

                String path=null;
                String srcTag="wechat_decode";
                if(!HookMedia.isImageBytes(plain)){
                    // 2) 回落磁盘（未加密明文 或 前 1024 字节 AES-128-ECB 加密）
                    path=findEmojiFile(key);
                    if(path!=null){
                        File f=new File(path);
                        long len=f.length();
                        resp.put("size",len);resp.put("path",path);
                        if(len>1536*1024){resp.put("ok",false);resp.put("err","too_large");HookState.net.send(resp.toString());return;}
                        if(len>0){
                            byte[] raw=new byte[(int)len];
                            java.io.FileInputStream in=new java.io.FileInputStream(f);
                            try{int off=0;while(off<raw.length){int r=in.read(raw,off,raw.length-off);if(r<0)break;off+=r;}}
                            finally{try{in.close();}catch(Throwable ignored){}}
                            if(HookMedia.isImageBytes(raw)){
                                plain=raw;srcTag="disk";
                            }else{
                                byte[] dec=HookEmojiDb.decryptEmojiInPlace(raw);
                                if(HookMedia.isImageBytes(dec)){
                                    plain=dec;srcTag="disk_decrypt";
                                }else{
                                    resp.put("raw_len",raw.length);
                                }
                            }
                        }
                    }
                    if(!HookMedia.isImageBytes(plain)){
                        // 2b) 磁盘没有/不是图，再看 EmojiInfo 里有没有直接存的明文 BLOB
                        try{byte[] dbBytes=HookEmojiDb.emojiBytesFromDb(key);if(HookMedia.isImageBytes(dbBytes)){plain=dbBytes;srcTag="db_blob";}}catch(Throwable ignored){}
                    }
                    if(!HookMedia.isImageBytes(plain)&&path==null){
                        // 2c) 磁盘无文件（未落盘的收藏表情）→ 用 cdnUrl + aeskey 拉取
                        try{byte[] cdnBytes=downloadEmoji(key);if(HookMedia.isImageBytes(cdnBytes)){plain=cdnBytes;srcTag="cdn";}}catch(Throwable ignored){}
                    }
                }
                if(!HookMedia.isImageBytes(plain)){
                    resp.put("ok",false);
                    resp.put("err",path==null?(decodeErr.isEmpty()?"file_not_found":"decode_failed"):"encrypted_on_disk");
                    if(!decodeErr.isEmpty())resp.put("decode_err",decodeErr);
                    HookState.net.send(resp.toString());return;
                }
                if(plain.length>1536*1024){
                    resp.put("ok",false);resp.put("err","too_large");HookState.net.send(resp.toString());return;
                }
                resp.put("src",srcTag);
                resp.put("bytes",plain.length);
                resp.put("b64",android.util.Base64.encodeToString(plain,android.util.Base64.NO_WRAP));
                resp.put("ok",true);
                HookState.net.send(resp.toString());
            }catch(Throwable t){
                try{resp.put("ok",false);resp.put("err",t.getClass().getSimpleName());HookState.net.send(resp.toString());}catch(Exception ignored){}
            }
        });
    }

    /** 在微信表情目录里按 md5 找原图；找不到返回 null。 */
    static String findEmojiFile(String md5){
        if(md5==null)return null;
        final String key=md5.trim().toLowerCase(java.util.Locale.ROOT);
        if(!key.matches("[0-9a-f]{32}"))return null;
        try{
            java.util.List<String> roots=new java.util.ArrayList<>();
            // 1) EmojiInfo.name 之类的列若含绝对路径，先试
            Object db=HookState.wechatDb;
            if(db!=null){
                android.database.Cursor c=null;
                try{
                    c=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                            new String[]{"name"},"md5=?",new String[]{key},null,null,null);
                    if(c!=null&&c.moveToNext()){
                        String nm=c.getString(0);
                        if(nm!=null&&nm.length()>8&&!nm.contains("收藏表情"))roots.add(nm);
                    }
                }catch(Throwable ignored){}
                finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
            }
            // 2) 扫 MicroMsg/<hash>/emoji 下的常见布局
            File micro=new File("/data/data/com.tencent.mm/MicroMsg");
            File[] subs=micro.listFiles();
            if(subs!=null){
                for(File sub:subs){
                    if(sub==null||!sub.isDirectory())continue;
                    File emojiRoot=new File(sub,"emoji");
                    if(!emojiRoot.isDirectory())continue;
                    String[] names={key,key+".png",key+".gif",key+".jpg",key+".webp"};
                    for(String nm:names){
                        File f=new File(emojiRoot,nm);
                        if(f.isFile()&&f.length()>0)return f.getPath();
                    }
                    // 3) 再宽一层：emoji/<2 位前缀>/<md5>[.ext]
                    File[] dirs=emojiRoot.listFiles();
                    if(dirs!=null){
                        for(File d:dirs){
                            if(d==null||!d.isDirectory())continue;
                            for(String nm:names){
                                File f=new File(d,nm);
                                if(f.isFile()&&f.length()>0)return f.getPath();
                            }
                        }
                    }
                    // 4) 前缀目录形式：emoji/<md5 前 2 位>/<md5>
                    File pre=new File(emojiRoot,key.substring(0,2));
                    if(pre.isDirectory()){
                        for(String nm:names){
                            File f=new File(pre,nm);
                            if(f.isFile()&&f.length()>0)return f.getPath();
                        }
                    }
                }
            }
            for(String cand:roots){
                File f=new File(cand);
                if(f.isFile()&&f.length()>0)return f.getPath();
            }
        }catch(Throwable ignored){}
        return null;
    }
}
