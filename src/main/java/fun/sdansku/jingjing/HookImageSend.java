package fun.sdansku.jingjing;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 发图链路：压缩编码、抽取图片元信息、等 CDN 初始化、落地原图文件。
 *
 * 从 {@link WechatHook} 拆出来是因为发一张图要走「编码 → 等 CDN → 上传 → 拿 fileId」
 * 这条完整链路，与接收、表情都无关；拆开后排查发图失败只需读这一处。
 */
final class HookImageSend {
    /** 工具类不创建实例。 */
    private HookImageSend() {}

    static void sendImageToWechat(String talker,String imagePath,boolean isRaw)throws Throwable{
        ensureCdnInit();
        Class<?> serviceCls=XposedHelpers.findClass("pa0.w",HookState.loader);
        Class<?> n0Cls=XposedHelpers.findClass("ni5.n0",HookState.loader);
        Class<?> paramCls=XposedHelpers.findClass("la0.g",HookState.loader);
        Class<?> extraCls=XposedHelpers.findClass("ea0.i0",HookState.loader);
        Class<?> y1Cls=XposedHelpers.findClass("l41.y1",HookState.loader);
        String fromUser=(String)XposedHelpers.callStaticMethod(y1Cls,"u");
        if(fromUser==null)fromUser="";
        Object service=XposedHelpers.callStaticMethod(n0Cls,"c",serviceCls);
        if(service==null)throw new NullPointerException("pa0.w null");
        Object lifecycle=null;
        try{
            lifecycle=XposedHelpers.callMethod(service,"getLifecycle");
            if(lifecycle!=null){
                try{XposedHelpers.callMethod(lifecycle,"d");}catch(Throwable ignored){}
                HookKeepAlive.advanceLifecycleToResumed(lifecycle);
            }
        }catch(Throwable ignored){}
        Object extra=XposedHelpers.newInstance(extraCls);
        XposedHelpers.setIntField(extra,"a",2);
        Object param=XposedHelpers.newInstance(paramCls,imagePath,isRaw?1:0,fromUser,talker,extra);
        XposedHelpers.setObjectField(param,"k","chatting_send_img");
        Object flow=XposedHelpers.callMethod(service,"Oj",param);
        if(lifecycle!=null)HookKeepAlive.advanceLifecycleToResumed(lifecycle);
        if(flow!=null){
            Object kp=XposedHelpers.callStaticMethod(XposedHelpers.findClass("pp0.i1",HookState.loader),"b");
            Object kh=XposedHelpers.getObjectField(kp,"h");
            Object scope=XposedHelpers.getObjectField(kh,"e");
            Class<?> flowCls=XposedHelpers.findClass("kotlinx.coroutines.flow.j",HookState.loader);
            Class<?> j0Cls=XposedHelpers.findClass("rt5.j0",HookState.loader);
            Class<?> contCls=XposedHelpers.findClass("kotlin.coroutines.Continuation",HookState.loader);
            Class<?> scopeCls=XposedHelpers.findClass("vf5.i",HookState.loader);
            Class<?> a1Cls=XposedHelpers.findClass("kotlinx.coroutines.a1",HookState.loader);
            Class<?> pCls=XposedHelpers.findClass("ya6.p",HookState.loader);
            Object j0=j0Cls.getConstructor(flowCls,String.class,String.class,contCls)
                    .newInstance(flow,"chatting_send_img",talker,null);
            Method launch=scopeCls.getMethod("c",scopeCls,a1Cls,pCls,int.class,Object.class);
            launch.invoke(null,scope,null,j0,3,null);
        }
    }

    /** Extracts [aeskey, bigUrl, md5, length] from b05.c or message XML content. */
    static String[] extractImageMeta(Object msg,String contentXml){
        String aeskey="",bigUrl="",md5="",lenStr="0";
        try{
            Class<?> b05c=XposedHelpers.findClassIfExists("b05.c",HookState.loader);
            if(b05c!=null){
                for(Method m:b05c.getDeclaredMethods()){
                    if("a".equals(m.getName())&&m.getParameterCount()==1&&m.getReturnType().getName().contains("fx4")){
                        m.setAccessible(true);
                        Object info=m.invoke(null,msg);
                        if(info!=null){
                            String a=HookXml.callStr(info,"j"),u=HookXml.callStr(info,"q"),x=HookXml.callStr(info,"x");
                            if(a!=null&&!a.isEmpty())aeskey=a;
                            if(u!=null&&!u.isEmpty())bigUrl=u;
                            if(x!=null&&!x.isEmpty())md5=x;
                            try{Object lv=XposedHelpers.callMethod(info,"getLength");if(lv instanceof Number)lenStr=String.valueOf(((Number)lv).longValue());}catch(Throwable ignored){}
                            break;
                        }
                    }
                }
            }
        }catch(Throwable ignored){}
        if((aeskey.isEmpty()||bigUrl.isEmpty()||md5.isEmpty())&&contentXml!=null&&contentXml.contains("<img")){
            int s=contentXml.indexOf("<img");
            int e=contentXml.indexOf('>',s);
            if(e>s){
                String tag=contentXml.substring(s,e);
                if(aeskey.isEmpty())aeskey=HookXml.xmlAttr(tag,"aeskey");
                if(bigUrl.isEmpty())bigUrl=HookXml.xmlAttr(tag,"cdnbigimgurl");
                if(bigUrl.isEmpty())bigUrl=HookXml.xmlAttr(tag,"cdnmidimgurl");
                if(md5.isEmpty())md5=HookXml.xmlAttr(tag,"md5");
                if("0".equals(lenStr)){String l=HookXml.xmlAttr(tag,"length");if(!l.isEmpty())lenStr=l;}
            }
        }
        return new String[]{aeskey,bigUrl,md5,lenStr};
    }

    static void ensureCdnHookEarly(){
        if(HookState.cdnHookTried)return;
        synchronized(WechatHook.class){
            if(HookState.cdnHookTried)return;
            HookState.cdnHookTried=true;
            try{
                Class<?> cdn=XposedHelpers.findClassIfExists("com.tencent.mars.cdn.CdnManager",HookState.loader);
                if(cdn==null){HookState.cdnHookTried=false;return;}
                for(Method m:cdn.getDeclaredMethods()){
                    if(java.lang.reflect.Modifier.isStatic(m.getModifiers())){
                        // P4 探测：捕获 createC2CDownload 的真实参数（文件/图片下载都要用它）
                        if("createC2CDownload".equals(m.getName())){
                            try{
                                XposedBridge.hookMethod(m,new XC_MethodHook(){
                                    @Override protected void afterHookedMethod(MethodHookParam p){
                                        try{
                                            StringBuilder ab=new StringBuilder("鲸鲸: cdn_create");
                                            for(Object a:p.args){
                                                ab.append(" | ").append(a==null?"null":
                                                        (a instanceof String ? ((String)a).length()>90?((String)a).substring(0,90)+"…":a
                                                                : a.getClass().getSimpleName()+":"+String.valueOf(a)));
                                            }
                                            Object req=p.getResult();
                                            if(req!=null){
                                                for(String fn:new String[]{"fileid","fileKey","fileType","bizid","msgType","savePath","customHeader","aeskey"}){
                                                    try{ ab.append(" ").append(fn).append("=").append(XposedHelpers.getObjectField(req,fn)); }
                                                    catch(Throwable ignored){}
                                                }
                                            }
                                            XposedBridge.log(ab.toString());
                                        }catch(Throwable ignored){}
                                    }
                                });
                            }catch(Throwable ignored){}
                        }
                        continue;
                    }
                    try{
                        XposedBridge.hookMethod(m,new XC_MethodHook(){
                            @Override protected void beforeHookedMethod(MethodHookParam p){
                                if(p.thisObject!=null)HookState.cdnInstance=p.thisObject;
                                String mn=m.getName().toLowerCase();
                                if(!HookState.diag)return;
                                if(mn.contains("getrecentdownloadinfo")||mn.contains("setdownloadquota"))return;
                                {
                                    try{
                                        StringBuilder sb=new StringBuilder("鲸鲸: cdn_call ").append(m.getName()).append("(");
                                        for(Object a:p.args){
                                            if(a==null){sb.append("null,");continue;}
                                            if(a instanceof String){String v=(String)a;sb.append(v.length()>70?v.substring(0,70)+"…":v).append(',');}
                                            else sb.append(a.getClass().getSimpleName()).append(',');
                                        }
                                        sb.append(')');
                                        XposedBridge.log(sb.toString());
                                    }catch(Throwable ignored){}
                                }
                            }
                        });
                    }catch(Throwable ignored){}
                }
            }catch(Throwable ignored){}
        }
    }

    /** Skips duplicate hook callbacks for the same image within 10s. */
    static boolean isRecentImage(String raw,String md5){
        String key=(md5!=null&&!md5.isEmpty())?md5:raw;
        if(key==null||key.isEmpty())return false;
        key=key.trim();
        int slash=key.lastIndexOf('/');
        if(slash>=0)key=key.substring(slash+1);
        if(key.isEmpty())return false;
        long now=SystemClock.elapsedRealtime();
        synchronized(HookState.recentImages){
            Long prev=HookState.recentImages.get(key);
            if(prev!=null&&now-prev<10000L){
                XposedBridge.log("鲸鲸: 图片短时去重 "+key);
                return true;
            }
            HookState.recentImages.remove(key);
            HookState.recentImages.put(key,now);
            while(HookState.recentImages.size()>64)HookState.recentImages.remove(HookState.recentImages.keySet().iterator().next());
        }
        return false;
    }

    static String buildFileId(String derHex){
        if(derHex==null||derHex.length()!=194)return derHex;
        try{
            StringBuilder sb=new StringBuilder(derHex);
            sb.replace(62,70,String.format(java.util.Locale.ROOT,"%08x",System.currentTimeMillis()/1000));
            if("150a".equals(sb.substring(152,156)))sb.replace(152,156,"152a");
            if("4c4dff".equals(sb.substring(170,176)))sb.replace(170,176,"4c4e63");
            return sb.toString();
        }catch(Throwable ignored){return derHex;}
    }

    static File originalTargetFile(String md5){
        if(md5==null||md5.length()!=32)return null;
        for(File dir:HookImage.imageDirs()){
            File sub=new File(new File(dir,md5.substring(0,2)),md5.substring(2,4));
            if(!sub.isDirectory())sub.mkdirs();
            return new File(sub,md5);
        }
        return null;
    }

    static void ensureCdnInit(){
        try{
            Class<?> s1Class=XposedHelpers.findClass("com.tencent.mm.modelcdntran.s1",HookState.loader);
            Object cdnZ=XposedHelpers.callStaticMethod(s1Class,"Hj");
            if(cdnZ!=null&&!XposedHelpers.getBooleanField(cdnZ,"g")){
                Class<?> mmCtx=XposedHelpers.findClass("com.tencent.mm.sdk.platformtools.MMApplicationContext",HookState.loader);
                Context c=(Context)XposedHelpers.callStaticMethod(mmCtx,"getContext");
                XposedHelpers.callMethod(cdnZ,"J7",c);
            }
            Object s1=XposedHelpers.callStaticMethod(s1Class,"Gj");
            if(s1!=null)XposedHelpers.callMethod(s1,"Lj",7);
        }catch(Throwable ignored){}
    }

    static boolean tyOrInitCdn(Object msg){return !HookState.cdnHookTried&&msg!=null;}
}
