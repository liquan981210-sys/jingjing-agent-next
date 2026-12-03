package fun.sdansku.jingjing;

import android.graphics.Bitmap;
import android.os.Handler;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 微信自定义格式的编解码：图片（含 wxgf）、语音（SILK ↔ WAV）、以及发图前的压缩。
 *
 * 从 {@link WechatHook} 拆出来是因为这些全是「一段字节进、另一段字节出」的纯转换，
 * 不读写钩子状态；拆开后补一种新格式只需动这里。
 * 每个解码器都按微信版本的类名做能力探测——找不到就如实报不支持，不猜格式。
 */
final class HookMedia {
    /** 工具类不创建实例。 */
    private HookMedia() {}

    static String encodeBestImage(String rawThumb,String aeskey,String bigUrl,String md5,String lenStr,long svrId){
        long expectLen=0;
        try{expectLen=Long.parseLong(lenStr);}catch(Throwable ignored){}
        File orig=null;
        if(md5!=null&&md5.length()==32){
            orig=HookEmojiDb.findMd5File(md5);
            if(orig==null&&!aeskey.isEmpty()&&!bigUrl.isEmpty()){
                orig=HookImage.fetchOriginalImage(aeskey,bigUrl,md5,expectLen,svrId);
            }
        }
        if(orig!=null&&orig.isFile()&&orig.length()>0){
            Bitmap bmp=decodeAnyImage(orig);
            if(bmp!=null){
                String b64=compressBitmapToB64(bmp,false);
                if(b64!=null){
                    XposedBridge.log("鲸鲸: 原图高清编码成功 file="+orig.length()+"B b64="+b64.length());
                    return b64;
                }
            }
        }
        return encodeImage(rawThumb);
    }

    static Bitmap decodeAnyImage(File file){
        byte[] head=new byte[4];
        try(FileInputStream fis=new FileInputStream(file)){
            if(fis.read(head)==4&&head[0]=='w'&&head[1]=='x'&&head[2]=='g'&&head[3]=='f'){
                return decodeWxgfToBitmap(file);
            }
        }catch(Throwable ignored){}
        String path=file.getAbsolutePath();
        BitmapFactory.Options probe=new BitmapFactory.Options();
        probe.inJustDecodeBounds=true;
        BitmapFactory.decodeFile(path,probe);
        if(probe.outWidth<=0||probe.outHeight<=0)return null;
        int sample=1;
        while(Math.max(probe.outWidth,probe.outHeight)/sample>HookState.IMAGE_MAX_EDGE*2)sample*=2;
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inSampleSize=sample;
        return BitmapFactory.decodeFile(path,opts);
    }

    static Bitmap decodeWxgfToBitmap(File wxgf){
        synchronized(HookState.WXGF_LOCK){
            try{
                Class<?> jni=XposedHelpers.findClassIfExists("com.tencent.mm.plugin.gif.MMWXGFJNI",HookState.loader);
                if(jni==null)return null;
                byte[] data=new byte[(int)wxgf.length()];
                try(FileInputStream fis=new FileInputStream(wxgf)){
                    int off=0;
                    while(off<data.length){int r=fis.read(data,off,data.length-off);if(r<0)break;off+=r;}
                }
                Method init=jni.getDeclaredMethod("nativeInitWxAMDecoder");init.setAccessible(true);
                long handle=(Long)init.invoke(null);
                if(handle==0)return null;
                try{
                    Method decHdr=jni.getDeclaredMethod("nativeDecodeBufferHeader",long.class,byte[].class,int.class);decHdr.setAccessible(true);
                    int rc1=(Integer)decHdr.invoke(null,handle,data,data.length);
                    Method getOpt=jni.getDeclaredMethod("nativeGetOption",long.class,byte[].class,int.class,int[].class);getOpt.setAccessible(true);
                    int[] opts=new int[16];
                    int rc2=(Integer)getOpt.invoke(null,handle,data,data.length,opts);
                    if(rc1!=0||rc2!=0)return null;
                    int w=opts[1],h=opts[2];
                    if(w<=0||h<=0||w>8000||h>8000)return null;
                    Bitmap bmp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
                    Method decFrm=jni.getDeclaredMethod("nativeDecodeBufferFrame",long.class,byte[].class,int.class,Bitmap.class,int[].class);decFrm.setAccessible(true);
                    int rc3=(Integer)decFrm.invoke(null,handle,data,data.length,bmp,new int[4]);
                    if(rc3!=0)return null;
                    // Copy out to safe Java-backed Bitmap before nativeUninit frees native pixels; never recycle original bmp.
                    return bmp.copy(Bitmap.Config.ARGB_8888,false);
                }finally{
                    try{Method u=jni.getDeclaredMethod("nativeUninit",long.class);u.setAccessible(true);u.invoke(null,handle);}catch(Throwable ignored){}
                }
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: wxgf 解码失败 "+t.getClass().getSimpleName());
                return null;
            }
        }
    }

    static String compressBitmapToB64(Bitmap bitmap,boolean recycleInput){
        if(bitmap==null)return null;
        Bitmap work=bitmap;
        try{
            int longest=Math.max(work.getWidth(),work.getHeight());
            if(longest>HookState.IMAGE_MAX_EDGE){
                float scale=(float)HookState.IMAGE_MAX_EDGE/longest;
                int nw=Math.max(1,Math.round(work.getWidth()*scale));
                int nh=Math.max(1,Math.round(work.getHeight()*scale));
                Bitmap scaled=Bitmap.createScaledBitmap(work,nw,nh,true);
                if(scaled!=work&&recycleInput)work.recycle();
                work=scaled;
                recycleInput=true;
            }
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            int q=82;
            while(q>=52){
                out.reset();
                if(!work.compress(Bitmap.CompressFormat.JPEG,q,out))return null;
                if(out.size()<=HookState.IMAGE_MAX_BYTES)return Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP);
                q-=10;
            }
            return out.size()<=HookState.IMAGE_MAX_BYTES?Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP):null;
        }finally{
            if(recycleInput&&work!=null)try{work.recycle();}catch(Throwable ignored){}
        }
    }

    static String encodeImage(String raw){
        File file=HookImage.resolveImage(raw);
        if(file==null)return null;
        Bitmap bmp=decodeAnyImage(file);
        return compressBitmapToB64(bmp,true);
    }

    static int parseVoiceSec(String xml){
        if(xml==null)return 0;
        String ms=HookXml.xmlAttr(xml,"voicelength");
        try{return ms.isEmpty()?0:Math.max(1,(int)Math.round(Long.parseLong(ms)/1000.0));}
        catch(Throwable ignored){return 0;}
    }

    static byte[] decodeSilkToWav(File amrFile){
        synchronized(HookState.SILK_LOCK){
            try{
                byte[] amr=new byte[(int)Math.min(amrFile.length(),512*1024)];
                try(FileInputStream fis=new FileInputStream(amrFile)){
                    int off=0;
                    while(off<amr.length){int r=fis.read(amr,off,amr.length-off);if(r<0)break;off+=r;}
                }
                Class<?> mr=XposedHelpers.findClass("com.tencent.mm.modelvoice.MediaRecorder",HookState.loader);
                int sr=(Integer)XposedHelpers.callStaticMethod(mr,"SilkGetEncSampleRate",amr,0L);
                if(sr<8000||sr>48000)sr=24000;
                long handle=(Long)XposedHelpers.callStaticMethod(mr,"SilkDecInit",sr,amr,amr.length,0L);
                if(handle==0L)return null;
                try{
                    short frameSamples=(short)(sr*20/1000);
                    byte[] pcmFrame=new byte[frameSamples*2];
                    ByteArrayOutputStream pcmOut=new ByteArrayOutputStream();
                    int frames=0;
                    while(frames<3000){
                        int rc=(Integer)XposedHelpers.callStaticMethod(mr,"SilkDoDec",pcmFrame,frameSamples,handle);
                        if(rc<0)break;
                        pcmOut.write(pcmFrame,0,pcmFrame.length);
                        frames++;
                        if(rc==0)break;
                    }
                    byte[] pcm=pcmOut.toByteArray();
                    if(pcm.length==0)return null;
                    return wrapWav(pcm,sr);
                }finally{
                    try{XposedHelpers.callStaticMethod(mr,"SilkDecUnInit",handle);}catch(Throwable ignored){}
                }
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: SILK 解码异常 "+t.getClass().getSimpleName());
                return null;
            }
        }
    }

    static byte[] wrapWav(byte[] pcm,int sr)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream(44+pcm.length);
        int byteRate=sr*2;
        out.write(new byte[]{'R','I','F','F'});
        HookXml.writeIntLE(out,36+pcm.length);
        out.write(new byte[]{'W','A','V','E','f','m','t',' '});
        HookXml.writeIntLE(out,16);
        HookXml.writeShortLE(out,1);
        HookXml.writeShortLE(out,1);
        HookXml.writeIntLE(out,sr);
        HookXml.writeIntLE(out,byteRate);
        HookXml.writeShortLE(out,2);
        HookXml.writeShortLE(out,16);
        out.write(new byte[]{'d','a','t','a'});
        HookXml.writeIntLE(out,pcm.length);
        out.write(pcm);
        return out.toByteArray();
    }

    static byte[] encodePcmToSilk(byte[] pcm,int sampleRate){
        synchronized(HookState.SILK_LOCK){
            try{
                Class<?> mr=XposedHelpers.findClass("com.tencent.mm.modelvoice.MediaRecorder",HookState.loader);
                long enc=(Long)XposedHelpers.callStaticMethod(mr,"SilkEncInit",sampleRate,24000,25000,0L);
                if(enc==0L)return null;
                try{
                    ByteArrayOutputStream out=new ByteArrayOutputStream();
                    out.write(0x02);
                    out.write("#!SILK_V3".getBytes("ASCII"));
                    short frameSamples=(short)(sampleRate*20/1000);
                    int chunkBytes=frameSamples*2;
                    byte[] inBuf=new byte[chunkBytes];
                    byte[] silkBuf=new byte[1024];
                    short[] outLen=new short[1];
                    for(int off=0;off+chunkBytes<=pcm.length;off+=chunkBytes){
                        System.arraycopy(pcm,off,inBuf,0,chunkBytes);
                        outLen[0]=0;
                        int rc=(Integer)XposedHelpers.callStaticMethod(mr,"SilkDoEnc",inBuf,frameSamples,silkBuf,outLen,false,enc);
                        if(rc==0&&outLen[0]>0){
                            HookXml.writeShortLE(out,outLen[0]);
                            out.write(silkBuf,0,outLen[0]);
                        }
                    }
                    out.write(0xFF);out.write(0xFF);
                    return out.toByteArray();
                }finally{
                    try{XposedHelpers.callStaticMethod(mr,"SilkEncUnInit",enc);}catch(Throwable ignored){}
                }
            }catch(Throwable t){
                XposedBridge.log("鲸鲸: SILK 编码异常 "+t.getClass().getSimpleName());
                return null;
            }
        }
    }

    static byte[] decodeByWechat(final String md5){
        if(HookState.emojiDecoderBroken)return null;
        final byte[][] holder=new byte[1][];
        Runnable task=()->{
            try{
                Object info=HookEmojiDb.emojiInfoOf(md5);
                if(info==null)return;
                Object svc=HookEmojiDb.emojiService();
                if(svc==null)return;
                Object api=XposedHelpers.callMethod(svc,"yj");
                if(api==null)return;
                Object r=null;
                try{r=XposedHelpers.callMethod(api,"E",info);}
                catch(Throwable first){
                    // 少数版本 E 的入参是 md5 字符串
                    r=XposedHelpers.callMethod(api,"E",md5);
                }
                byte[] out=HookEmojiDb.imageBytes(r);
                if(out!=null){holder[0]=out;HookState.emojiDecoderMiss=0;}
            }catch(Throwable t){
                String n=t.getClass().getSimpleName();
                if(n.contains("ClassNotFound")||n.contains("NoSuchMethod")||n.contains("NoClassDef")){
                    // 门面类/方法名对不上：本次进程内不再逐条试，省掉每条 4s 的空转
                    HookState.emojiDecoderBroken=true;
                }
                XposedBridge.log("鲸鲸: 表情解码失败 md5="+md5+" "+n+" "+t.getMessage());
            }
        };
        Handler h=HookState.main;
        if(h==null){task.run();return holder[0];}
        // 表情服务要走微信主线程的 storage/coroutine，统一在主线程跑，超时就放弃回落磁盘
        final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
        final Runnable job=task;
        if(!h.post(()->{try{job.run();}finally{latch.countDown();}}))return null;
        try{
            if(!latch.await(4,TimeUnit.SECONDS)){
                XposedBridge.log("鲸鲸: 表情解码超时 md5="+md5);
                return null;
            }
        }catch(InterruptedException ie){
            Thread.currentThread().interrupt();
            return null;
        }
        return holder[0];
    }

    static boolean isImageBytes(byte[] b){
        if(b==null||b.length<8)return false;
        if((b[0]&0xFF)==0x89&&b[1]=='P'&&b[2]=='N'&&b[3]=='G')return true;
        if((b[0]&0xFF)==0xFF&&(b[1]&0xFF)==0xD8)return true;
        if(b[0]=='G'&&b[1]=='I'&&b[2]=='F'&&b[3]=='8')return true;
        if(b.length>=12&&b[0]=='R'&&b[1]=='I'&&b[2]=='F'&&b[3]=='F'
                &&b[8]=='W'&&b[9]=='E'&&b[10]=='B'&&b[11]=='P')return true;
        if(b[0]=='B'&&b[1]=='M')return true;
        try{
            BitmapFactory.Options o=new BitmapFactory.Options();
            o.inJustDecodeBounds=true;
            BitmapFactory.decodeByteArray(b,0,b.length,o);
            return o.outWidth>0&&o.outHeight>0;
        }catch(Throwable t){
            return false;
        }
    }

    static byte[] maybeWxamToGif(byte[] b){
        if(!HookXml.isWxam(b))return b;
        try{
            byte[] gif=(byte[])XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("com.tencent.mm.plugin.gif.MMWXGFJNI",HookState.loader),
                    "nativeWxamToGif",b);
            return (gif!=null&&gif.length>0)?gif:b;
        }catch(Throwable t){
            return b;
        }
    }

    static byte[] hex2bytes(String hex){
        if(hex==null||hex.length()<32||hex.length()%2!=0)return null;
        int n=hex.length()/2;
        byte[] out=new byte[n];
        for(int i=0;i<n;i++){
            int hi=Character.digit(hex.charAt(i*2),16);
            int lo=Character.digit(hex.charAt(i*2+1),16);
            if(hi<0||lo<0)return null;
            out[i]=(byte)((hi<<4)|lo);
        }
        return out;
    }
}
