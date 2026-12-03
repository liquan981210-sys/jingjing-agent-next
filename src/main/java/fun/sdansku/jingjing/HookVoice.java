package fun.sdansku.jingjing;

import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 语音文件定位：在微信缓存目录里按名字或时间找语音文件并读取。
 *
 * 从 {@link WechatHook} 拆出来是因为这些是彼此独立的小工具，留在钩子类里只会挤占篇幅；
 * 每个方法都只做一件事，调用方按需取用。
 */
final class HookVoice {
    /** 工具类不创建实例。 */
    private HookVoice() {}

    static File findVoiceFile(String raw){
        if(raw==null||raw.isEmpty())return null;
        File base=HookState.context.getFilesDir()==null?null:HookState.context.getFilesDir().getParentFile();
        if(base==null)return null;
        File[] accounts=new File(base,"MicroMsg").listFiles();
        if(accounts==null)return null;
        for(File acc:accounts){
            File v2=new File(acc,"voice2");
            if(!v2.isDirectory())continue;
            File hit=searchVoice(v2,raw,3);
            if(hit!=null)return hit;
        }
        return null;
    }

    static File searchVoice(File dir,String token,int depth){
        if(dir==null||depth<0)return null;
        File[] kids=dir.listFiles();
        if(kids==null)return null;
        for(File k:kids){
            try{if(k.isFile()&&k.getName().contains(HookState.token)&&k.length()>10)return k;}catch(Throwable ignored){}
        }
        if(depth==0)return null;
        for(File k:kids){
            try{if(k.isDirectory()){File h=searchVoice(k,HookState.token,depth-1);if(h!=null)return h;}}catch(Throwable ignored){}
        }
        return null;
    }

    static File pollVoiceFile(String raw,long timeoutMs){
        long deadline=SystemClock.elapsedRealtime()+timeoutMs;
        while(true){
            File hit=findVoiceFile(raw);
            if(hit!=null&&hit.length()>32)return hit;
            if(SystemClock.elapsedRealtime()>=deadline)return hit;
            try{Thread.sleep(300);}catch(InterruptedException ignored){return hit;}
        }
    }

    static byte[] readFileBytes(File f)throws IOException{
        long len=f.length();
        if(len<=0||len>4L*1024*1024)return null;
        byte[] b=new byte[(int)len];
        FileInputStream in=new FileInputStream(f);
        try{
            int off=0;
            while(off<b.length){int r=in.read(b,off,b.length-off);if(r<0)break;off+=r;}
            if(off==b.length)return b;
            byte[] t=new byte[off];
            System.arraycopy(b,0,t,0,off);
            return t.length>0?t:null;
        }finally{try{in.close();}catch(Throwable ignored){}}
    }
}
