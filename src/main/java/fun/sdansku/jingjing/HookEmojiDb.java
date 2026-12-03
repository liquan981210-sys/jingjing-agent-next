package fun.sdansku.jingjing;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 表情库的内部读写：按 md5 查记录与文件、解密落盘、取服务实例。
 *
 * 从 {@link WechatHook} 拆出来是因为这些都是对微信表情表与缓存目录的存取细节，
 * 与「什么时候发哪个表情」无关；拆开后 {@link HookEmoji} 只负责收发决策。
 */
final class HookEmojiDb {
    /** 工具类不创建实例。 */
    private HookEmojiDb() {}

    /** m5.f().c() → 表情存储单例；取不到就试 m5.f.c()，都失败返回 null。 */
    static Object emojiStorage(){
        Object cached=HookState.emojiStore;
        if(cached!=null)return cached;
        Object st=null;
        try{
            Object holder=XposedHelpers.callStaticMethod(XposedHelpers.findClass("m5",HookState.loader),"f");
            if(holder!=null){
                try{st=XposedHelpers.callMethod(holder,"c");}
                catch(Throwable t){st=holder;}
            }
        }catch(Throwable ignored){}
        if(st==null){
            try{st=XposedHelpers.callStaticMethod(XposedHelpers.findClass("m5.f",HookState.loader),"c");}
            catch(Throwable ignored){}
        }
        if(st==null){
            try{
                Object holder=XposedHelpers.callStaticMethod(XposedHelpers.findClass("m5.f",HookState.loader),"f");
                if(holder!=null)st=XposedHelpers.callMethod(holder,"c");
            }catch(Throwable ignored){}
        }
        if(st!=null)HookState.emojiStore=st;
        return st;
    }

    /** 微信磁盘表情解密：只加密前 min(len,1024) 字节（AES-128-ECB NoPadding），1024 之后本身就是明文。 */
    static byte[] decryptEmojiInPlace(byte[] raw){
        if(raw==null||raw.length<16)return null;
        if(HookMedia.isImageBytes(raw))return raw;
        String k=emojiKey();
        if(k.length()<16)return null;
        int n=Math.min(raw.length,1024);
        int aligned=(n/16)*16;
        if(aligned<16)return null;
        try{
            byte[] keyBytes=k.substring(0,16).getBytes("UTF-8");
            javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,new javax.crypto.spec.SecretKeySpec(keyBytes,"AES"));
            byte[] plainHead=cipher.doFinal(raw,0,aligned);
            if(plainHead==null||plainHead.length<16)return null;
            byte[] out=java.util.Arrays.copyOf(raw,raw.length);
            System.arraycopy(plainHead,0,out,0,Math.min(plainHead.length,aligned));
            out=HookMedia.maybeWxamToGif(out);
            return HookMedia.isImageBytes(out)?out:null;
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 表情前1K解密失败 "+t.getClass().getSimpleName());
            return null;
        }
    }

    static String emojiKey(){
        String k=HookState.emojiKeyCache;
        if(!k.isEmpty())return k;
        Object db=HookState.wechatDb;
        if(db==null)return "";
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                    new String[]{"md5"},"catalog=?",new String[]{"153"},null,null,null);
            if(c!=null&&c.moveToNext()){
                String v=c.getString(0);
                if(v!=null&&v.trim().length()>=16)HookState.emojiKeyCache=v.trim();
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        return HookState.emojiKeyCache;
    }

    /** 兜底：EmojiInfo 里若直接存了明文图（个别版本的 content/thumb 是 BLOB），取出来用。 */
    static byte[] emojiBytesFromDb(String md5){
        Object db=HookState.wechatDb;
        if(db==null)return null;
        android.database.Cursor c=null;
        try{
            c=(android.database.Cursor)XposedHelpers.callMethod(db,"E","EmojiInfo",
                    new String[]{"content"},"md5=?",new String[]{md5},null,null,null);
            if(c!=null&&c.moveToNext()&&c.getType(0)==android.database.Cursor.FIELD_TYPE_BLOB){
                byte[] b=c.getBlob(0);
                if(HookMedia.isImageBytes(b))return b;
            }
        }catch(Throwable ignored){
        }finally{if(c!=null)try{c.close();}catch(Throwable ignored){}}
        return null;
    }

    /** 表情子服务实例（ni5.n0.c(c72.t)）：拿到一次就缓存，失败不缓存以便下次重试。 */
    static Object emojiService(){
        Object cached=HookState.emojiSvc;
        if(cached!=null)return cached;
        Object svc=XposedHelpers.callStaticMethod(XposedHelpers.findClass("ni5.n0",HookState.loader),"c",
                XposedHelpers.findClass("c72.t",HookState.loader));
        if(svc!=null){
            HookState.emojiSvc=svc;
            HookState.emojiDecoderMiss=0;
        }else if(++HookState.emojiDecoderMiss>=3){
            HookState.emojiDecoderBroken=true;
            XposedBridge.log("鲸鲸: 表情解码服务连续取不到，本次进程改用磁盘回落");
        }
        return svc;
    }

    /**
     * EmojiInfo 实例：优先 m5.f().c().k3(md5) 从微信存储按 md5 查；
     * 查不到（本地记录被清理）就 new EmojiInfo(md5)，让解码器自己按 md5 去找。
     */
    static Object emojiInfoOf(String md5){
        Object st=emojiStorage();
        if(st!=null){
            try{
                Object v=XposedHelpers.callMethod(st,"k3",md5);
                if(v!=null)return v;
            }catch(Throwable ignored){}
        }
        Class<?> cls=WechatHook.emojiInfoClass();
        if(cls!=null){
            try{return XposedHelpers.newInstance(cls,md5);}catch(Throwable ignored){}
        }
        return null;
    }

    static File findMd5File(String md5){
        if(md5==null||md5.length()!=32)return null;
        for(File dir:HookImage.imageDirs()){
            File cand=new File(new File(new File(dir,md5.substring(0,2)),md5.substring(2,4)),md5);
            try{if(cand.isFile()&&cand.length()>10240)return cand;}catch(Throwable ignored){}
        }
        return null;
    }

    /** 解码器返回值 → 明文图字节：byte[] / Bitmap / File / 路径字符串 / ByteBuffer。 */
    static byte[] imageBytes(Object r){
        if(r==null)return null;
        if(r instanceof byte[]){
            byte[] b=(byte[])r;
            return b.length>0?b:null;
        }
        if(r instanceof Bitmap){
            ByteArrayOutputStream bos=new ByteArrayOutputStream();
            try{
                ((Bitmap)r).compress(Bitmap.CompressFormat.PNG,100,bos);
                byte[] b=bos.toByteArray();
                return b.length>0?b:null;
            }catch(Throwable t){
                return null;
            }finally{try{bos.close();}catch(Throwable ignored){}}
        }
        if(r instanceof File){
            try{return HookVoice.readFileBytes((File)r);}catch(Throwable t){return null;}
        }
        if(r instanceof CharSequence){
            String s=r.toString();
            if(s.length()>0&&s.length()<512){
                File f=new File(s);
                if(f.isFile()){
                    try{return HookVoice.readFileBytes(f);}catch(Throwable ignored){}
                }
            }
            return null;
        }
        if(r instanceof java.nio.ByteBuffer){
            java.nio.ByteBuffer buf=((java.nio.ByteBuffer)r).duplicate();
            byte[] b=new byte[buf.remaining()];
            buf.get(b);
            return b.length>0?b:null;
        }
        return null;
    }
}
