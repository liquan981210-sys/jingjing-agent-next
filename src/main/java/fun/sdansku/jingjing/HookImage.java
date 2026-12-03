package fun.sdansku.jingjing;

import android.os.SystemClock;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 图片原图定位：按文件名在微信图片目录里找、按 CDN 结果解析落地文件、必要时等原图下载完成。
 *
 * 从 {@link WechatHook} 拆出来是因为这一块只在文件系统与 CDN 回调之间搬运，
 * 与钩子注册、消息捕获无关；拆开后改图片查找策略只需动这里。
 */
final class HookImage {
    /** 工具类不创建实例。 */
    private HookImage() {}

    static File fetchOriginalImage(String aeskey,String bigUrl,String md5,long expectLen,long svrId){
        synchronized(HookState.origInFlight){
            if(HookState.origInFlight.containsKey(md5))return null;
            HookState.origInFlight.put(md5,SystemClock.elapsedRealtime());
        }
        try{
            Class<?> cdn=XposedHelpers.findClassIfExists("com.tencent.mars.cdn.CdnManager",HookState.loader);
            Class<?> reqCls=XposedHelpers.findClassIfExists("com.tencent.mars.cdn.CdnManager$C2CDownloadRequest",HookState.loader);
            Class<?> cbCls=XposedHelpers.findClassIfExists("com.tencent.mars.cdn.CdnManager$DownloadCallback",HookState.loader);
            if(cdn==null||reqCls==null||cbCls==null)return null;

            HookImageSend.ensureCdnHookEarly();
            Object inst=HookState.cdnInstance;
            if(inst==null){
                try{
                    for(Method cm:cdn.getDeclaredMethods()){
                        if("OnJniCreateCdnManagerFromContext".equals(cm.getName())&&java.lang.reflect.Modifier.isStatic(cm.getModifiers())){
                            cm.setAccessible(true);
                            cm.invoke(null,HookState.context);
                        }
                    }
                }catch(Throwable ignored){}
                long dead=SystemClock.elapsedRealtime()+2000;
                while(HookState.cdnInstance==null&&SystemClock.elapsedRealtime()<dead){try{Thread.sleep(150);}catch(InterruptedException ignored){break;}}
                inst=HookState.cdnInstance;
            }
            if(inst==null){
                for(java.lang.reflect.Field f:cdn.getDeclaredFields()){
                    if(java.lang.reflect.Modifier.isStatic(f.getModifiers())&&cdn.isAssignableFrom(f.getType())){
                        f.setAccessible(true);
                        Object v=f.get(null);
                        if(v!=null){inst=v;HookState.cdnInstance=v;break;}
                    }
                }
            }
            if(inst==null){XposedBridge.log("鲸鲸: 原图跳过(无 CdnManager 实例)");return null;}

            File target=HookImageSend.originalTargetFile(md5);
            if(target==null)return null;
            String targetPath=target.getAbsolutePath();
            String fileKey="adownimg_cf8f8e41a49c1185_"+(System.currentTimeMillis()/1000)+"_1_hevc";
            Object req=null;
            try{
                for(Method cm:cdn.getDeclaredMethods()){
                    if("createC2CDownload".equals(cm.getName())&&cm.getParameterCount()==5&&java.lang.reflect.Modifier.isStatic(cm.getModifiers())){
                        cm.setAccessible(true);
                        req=cm.invoke(null,bigUrl,fileKey,targetPath,3,"");
                        break;
                    }
                }
            }catch(Throwable ignored){}
            if(req==null)req=reqCls.newInstance();

            XposedHelpers.setObjectField(req,"aeskey",aeskey);
            XposedHelpers.setObjectField(req,"fileid",HookImageSend.buildFileId(bigUrl));
            XposedHelpers.setObjectField(req,"fileKey",fileKey);
            XposedHelpers.setIntField(req,"fileType",2);
            XposedHelpers.setIntField(req,"bizid",1);
            XposedHelpers.setIntField(req,"certificateVerifyPolicy",1);
            XposedHelpers.setIntField(req,"msgType",1);
            XposedHelpers.setIntField(req,"requestVideoFormat",1);
            XposedHelpers.setIntField(req,"apptype",0);
            XposedHelpers.setObjectField(req,"customHeader","source_format:1\r\nmsgid:"+svrId+"\r\nsource_filesize:0");
            XposedHelpers.setObjectField(req,"supportFormats",new int[]{1,2});
            XposedHelpers.setObjectField(req,"savePath",targetPath);

            Object cb=java.lang.reflect.Proxy.newProxyInstance(HookState.loader,new Class<?>[]{cbCls},(proxy,method,args)->{
                Class<?> rt=method.getReturnType();
                if(rt==boolean.class)return false;
                if(rt==int.class)return 0;
                if(rt==long.class)return 0L;
                return null;
            });

            Method start=null;
            for(Method m:cdn.getDeclaredMethods()){
                if("OnJniStartC2CDownload".equals(m.getName())){start=m;break;}
            }
            if(start==null)return null;
            start.setAccessible(true);
            int rc=(Integer)start.invoke(inst,req,cb);
            if(rc!=0){XposedBridge.log("鲸鲸: 原图下载启动失败 rc="+rc);return null;}

            long threshold=Math.max(expectLen/10L,15000L);
            long deadline=SystemClock.elapsedRealtime()+7500L;
            while(SystemClock.elapsedRealtime()<deadline){
                if(target.isFile()&&target.length()>=threshold)return target;
                try{Thread.sleep(350);}catch(InterruptedException ignored){return null;}
            }
            if(target.isFile()&&target.length()>10000L)return target;
            return null;
        }catch(Throwable t){
            XposedBridge.log("鲸鲸: 原图下载异常 "+t.getClass().getSimpleName());
            return null;
        }finally{
            synchronized(HookState.origInFlight){HookState.origInFlight.remove(md5);}
        }
    }

    /** Image message field: WeChat keeps a thumbnail path here, absolute or scheme-prefixed. */
    static String imagePath(Object msg){
        for(String field:new String[]{"field_imgPath","field_imgPath2"}){
            try{
                Object v=XposedHelpers.getObjectField(msg,field);
                if(v instanceof String&&!((String)v).isEmpty())return (String)v;
            }catch(Throwable ignored){
            }
        }
        return null;
    }

    static String tail(String raw){
        if(raw==null)return "null";
        return raw.length()<=60?raw:raw.substring(raw.length()-60);
    }

    static ArrayList<File> imageDirs(){
        ArrayList<File> cached=HookState.imageDirs;
        if(cached!=null)return cached;
        ArrayList<File> out=new ArrayList<>();
        File base=HookState.context.getFilesDir()==null?null:HookState.context.getFilesDir().getParentFile();
        if(base!=null){
            File[] kids=new File(base,"MicroMsg").listFiles();
            if(kids!=null){
                for(File k:kids){
                    File i2=new File(k,"image2");
                    try{if(i2.isDirectory())out.add(i2);}catch(Throwable ignored){}
                }
            }
        }
        if(!out.isEmpty())HookState.imageDirs=out;
        return out;
    }

    static File resolveImage(String raw){
        if(raw==null)return null;
        String p=raw.trim();
        int scheme=p.indexOf("://");
        if(scheme>0)p=p.substring(scheme+3);
        if(p.startsWith("/")){
            File direct=new File(p);
            try{if(direct.isFile()&&direct.length()>0)return direct;}catch(Throwable ignored){}
        }
        File base=HookState.context.getFilesDir()==null?null:HookState.context.getFilesDir().getParentFile();
        if(base!=null){
            File rel=new File(base,p);
            try{if(rel.isFile()&&rel.length()>0)return rel;}catch(Throwable ignored){}
        }
        String name=p;
        int slash=name.lastIndexOf('/');
        if(slash>=0)name=name.substring(slash+1);
        if(name.isEmpty())return null;
        String[] wanted=name.startsWith("th_")
                ?new String[]{name,name.substring(3)}
                :new String[]{name};
        long t0=SystemClock.elapsedRealtime();
        for(File dir:imageDirs()){
            for(String target:wanted){
                File hit=searchByName(dir,target,3);
                if(hit!=null){
                    XposedBridge.log("鲸鲸: 图片命中 "+target+" 用时 "+(SystemClock.elapsedRealtime()-t0)+"ms");
                    return hit;
                }
            }
        }
        XposedBridge.log("鲸鲸: 图片未找到 "+name+" 扫描 "+(SystemClock.elapsedRealtime()-t0)+"ms dirs="+imageDirs().size());
        return null;
    }

    static File searchByName(File dir,String name,int depth){
        if(dir==null||depth<0)return null;
        File direct=new File(dir,name);
        try{if(direct.isFile())return direct;}catch(Throwable ignored){}
        File[] kids=dir.listFiles();
        if(kids==null)return null;
        for(File k:kids){
            try{if(k.isFile()&&name.equals(k.getName()))return k;}catch(Throwable ignored){}
        }
        for(File k:kids){
            try{
                if(k.isDirectory()){
                    File hit=searchByName(k,name,depth-1);
                    if(hit!=null)return hit;
                }
            }catch(Throwable ignored){}
        }
        return null;
    }
}
