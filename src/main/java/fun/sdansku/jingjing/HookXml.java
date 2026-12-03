package fun.sdansku.jingjing;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 微信内部结构的读写小工具：XML 取标签、按字段名安全取值与写回、小端写入。
 *
 * 从 {@link WechatHook} 拆出来是因为这些是彼此独立的小工具，留在钩子类里只会挤占篇幅；
 * 每个方法都只做一件事，调用方按需取用。
 */
final class HookXml {
    /** 工具类不创建实例。 */
    private HookXml() {}

    static String tagOf(String xml,String tag){
        int s=xml.indexOf("<"+tag+">");
        if(s<0)return "";
        s+=(tag.length()+2);
        int e=xml.indexOf("</"+tag+">",s);
        if(e<0)return "";
        String v=xml.substring(s,e).trim();
        if(v.startsWith("<![CDATA[")&&v.endsWith("]]>"))v=v.substring(9,v.length()-3);
        return v.trim();
    }

    static String xmlAttr(String tag,String attr){
        if(tag==null||attr==null)return "";
        int ai=tag.indexOf(attr+"=\"");
        if(ai<0)return "";
        int end=tag.indexOf('"',ai+attr.length()+2);
        return end>ai?tag.substring(ai+attr.length()+2,end):"";
    }

    static boolean fieldExists(Class<?> cls,String name){
        for(Class<?> c=cls;c!=null&&c!=Object.class;c=c.getSuperclass()){
            try{c.getDeclaredField(name);return true;}catch(Throwable ignored){}
        }
        return false;
    }

    static String safeField(Object obj,String name){
        try{
            Object v=XposedHelpers.getObjectField(obj,name);
            return v==null?"":String.valueOf(v).trim();
        }catch(Throwable ignored){return "";}
    }

    static String safeFieldStr(Object obj,String field){
        try{Object v=XposedHelpers.getObjectField(obj,field);return v==null?"":String.valueOf(v).trim();}
        catch(Throwable ignored){return "";}
    }

    static String callStr(Object obj,String method){
        try{Object r=XposedHelpers.callMethod(obj,method);return r==null?"":String.valueOf(r);}catch(Throwable ignored){return "";}
    }

    static void writeIntLE(ByteArrayOutputStream o,int v){
        o.write(v&0xFF);o.write((v>>8)&0xFF);o.write((v>>16)&0xFF);o.write((v>>24)&0xFF);
    }

    static void writeShortLE(ByteArrayOutputStream o,int v){
        o.write(v&0xFF);o.write((v>>8)&0xFF);
    }

    static boolean isWxam(byte[] b){
        return b!=null&&b.length>=4&&b[0]=='W'&&b[1]=='X'&&b[2]=='G'&&b[3]=='F';
    }
}
