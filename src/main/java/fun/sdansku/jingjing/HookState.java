package fun.sdansku.jingjing;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Handler;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * 钩子的共享状态：微信对象引用、各类缓存、开关快照与内部通道。
 *
 * 从 {@link WechatHook} 拆出来是因为这些字段被十几个 Hook* 类共同读写，
 * 放在钩子类里会让它永远瘦不下来；集中到一个容器后，各处只依赖状态本身。
 */
final class HookState {
    /** 工具类不创建实例。 */
    private HookState() {}

    static final String APP="fun.sdansku.jingjing";

    static final String HOST="127.0.0.1";

    static final int PORT=38999;

    static final long RETRY_MS=3000;

    static volatile String token="";

    static final Set<String> SUPPORTED=new HashSet<>(Arrays.asList("8.0.78","8.0.79"));

    static volatile String wxVersion="";

    static Context context;

    static boolean installed;

    static ClassLoader loader;
    /** 诊断日志开关（随 cfg 帧下发，默认关）。 */
    static volatile boolean diag=false;
    /** 下载参数 hook 是否已装。 */
    static volatile boolean dlWatched=false;
    /** 已观察过的下载目标路径（去重）。 */
    static final java.util.Set<String> dlSeen=
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    static Handler main;

    static long started;

    static volatile Set<String> allowed=new HashSet<>();

    static volatile boolean enabled;

    static volatile boolean imageOn=true;

    static volatile boolean voiceOn=true;

    static volatile boolean emojiOn=true;

    static volatile boolean patOn=true;

    static volatile boolean patBackOn=true;

    static volatile boolean autoSendOn=false;

    static volatile boolean atListReliable=false;

    static volatile long lastLocalSendAt=0L;

    static volatile java.util.concurrent.CountDownLatch patAckLatch=null;

    static final boolean DEBUG_DETAIL=false;

    static final java.util.Random patBackRoll=new java.util.Random();

    static volatile int replyDelayMin=0;

    static volatile int replyDelayMax=1;

    static volatile int patBackChance=100;

    static volatile boolean quoteReplyOn=true;

    static volatile boolean keepAliveOn=true;

    static volatile boolean keepAliveHooked=false;

    static volatile boolean keepAliveStarted=false;

    static final Map<String,Long> patBackAt=new HashMap<>();

    static volatile long lastPatMsgId=0L;

    static volatile boolean patPollStarted=false;

    static final Object SILK_LOCK=new Object();

    static volatile Object wechatDb;

    static final Map<String,String> selfGroupNicks=new HashMap<>();

    static final ExecutorService imageJobs=Executors.newSingleThreadExecutor();

    static final ExecutorService sendJobs=Executors.newFixedThreadPool(2);

    static volatile Object emojiSvc;

    static volatile Object emojiStore;

    static volatile boolean emojiDecoderBroken=false;

    static volatile int emojiDecoderMiss=0;

    static final int IMAGE_MAX_EDGE=1280;

    static final int IMAGE_MAX_BYTES=600*1024;

    static volatile boolean cdnHookTried;

    static volatile Object cdnInstance;

    static final Object WXGF_LOCK=new Object();

    static final Map<String,Long> origInFlight=new HashMap<>();

    static final LinkedHashMap<String,Bundle> pending=new LinkedHashMap<>();

    static final Set<Method> hooked=new HashSet<>();

    static final LinkedHashMap<String,Boolean> seen=new LinkedHashMap<>();

    static final LinkedHashMap<String,String> lastTrigger=new LinkedHashMap<>();

    static final LinkedHashMap<String,String> lastTriggerById=new LinkedHashMap<>();

    static final LinkedHashMap<String,Long> recentImages=new LinkedHashMap<>();

    static final LinkedHashMap<String,Long> recentTexts=new LinkedHashMap<>();

    static final Net net=new Net();

    static volatile ArrayList<File> imageDirs;

    static volatile String emojiKeyCache="";

    static volatile String selfWxidCache="";

    static final java.util.LinkedHashMap<String,Long> patSeen=new java.util.LinkedHashMap<>();

    static volatile long patBackGuardUntil=0;

    static final boolean PAT_BACK_REAL=true;

    static volatile boolean marsKeepInstalled=false;

    static final int SYNC_HEARTBEAT_DEFAULT_SEC=10;

    static final long PAT_ROOM_WINDOW_MS=60_000L;

    static final class Net {
        /** msg/img frames kept while the link is down; bounded, oldest dropped first. */
        static final int RESEND_MAX=32;
        /** A frame captured longer ago than this is never replayed. */
        static final long RESEND_TTL_MS=60000;
        /** Reconnect if the server stays silent longer than this. */
        static final long HEARTBEAT_TIMEOUT_MS=50000;
        final LinkedBlockingQueue<Outbound> out=new LinkedBlockingQueue<>(256);
        /** Pending msg/img frames in capture order, keyed by message id. */
        final LinkedHashMap<String,Resend> resend=new LinkedHashMap<>();
        volatile WechatHook.Session session;
        volatile long lastRxAt;
        volatile long lastBeatTxAt;
        boolean started;
        boolean complained;
        volatile boolean connected;

        void start(){
            synchronized(this){if(started)return;started=true;}
            Thread t=new Thread(this::supervise,"jingjing-hook-net");
            t.setDaemon(true);
            t.start();
        }

        static final class Outbound {
            final String resendId;
            final String frame;
            final long at;
            Outbound(String resendId,String frame,long at){
                this.resendId=resendId;
                this.frame=frame;
                this.at=at;
            }
        }

        static final class Resend {
            final String frame;
            final long at;
            Resend(String frame,long at){this.frame=frame;this.at=at;}
        }

        void enqueue(Outbound item){
            if(item==null||item.frame==null)return;
            if(!out.offer(item)){
                Outbound dropped=out.poll();
                if(dropped!=null&&dropped.resendId!=null)parkResend(dropped.resendId,dropped.frame,dropped.at);
                out.offer(item);
            }
        }

        /** Control/ack frames (hello, chat, sent): never parked into resend. */
        void send(String frame){
            if(frame==null)return;
            enqueue(new Outbound(null,frame,0L));
        }

        /** Sends now when the link is up, otherwise parks the frame (deduped by id) for the next flush. */
        void offer(String id,String frame,long at){
            if(frame==null)return;
            synchronized(resend){
                if(connected){
                    enqueue(new Outbound(id,frame,at));
                    return;
                }
                parkLocked(id,frame,at);
                if(connected)flushPending();
            }
        }

        void parkResend(String id,String frame,long at){
            if(id==null||frame==null)return;
            if(SystemClock.elapsedRealtime()-at>RESEND_TTL_MS)return;
            synchronized(resend){parkLocked(id,frame,at);}
        }

        void parkLocked(String id,String frame,long at){
            resend.remove(id);
            resend.put(id,new Resend(frame,at));
            while(resend.size()>RESEND_MAX)resend.remove(resend.keySet().iterator().next());
        }

        /** Re-parks unsent msg/img items and drops stale control frames before a new handshake. */
        void drainOutToResend(){
            Outbound item;
            while((item=out.poll())!=null){
                if(item.resendId!=null)parkResend(item.resendId,item.frame,item.at);
            }
        }

        /** Replays parked frames in capture order after a successful connect; drops stale ones first. */
        void flushPending(){
            synchronized(resend){
                if(resend.isEmpty())return;
                long now=SystemClock.elapsedRealtime();
                int stale=0;
                Iterator<Resend> it=resend.values().iterator();
                while(it.hasNext()){
                    if(now-it.next().at>RESEND_TTL_MS){it.remove();stale++;}
                }
                if(stale>0)XposedBridge.log("鲸鲸: resend_drop stale="+stale);
                int n=0;
                for(java.util.Map.Entry<String,Resend> e:resend.entrySet()){
                    Resend r=e.getValue();
                    enqueue(new Outbound(e.getKey(),r.frame,r.at));
                    n++;
                }
                resend.clear();
                if(n>0)XposedBridge.log("鲸鲸: resend_flush n="+n);
            }
        }

        void supervise(){
            while(true){
                WechatHook.Session s=null;
                try{
                    token=HookLink.readToken();
                    if(token.isEmpty()){
                        if(!complained){
                            complained=true;
                            XposedBridge.log("鲸鲸: 缺少握手 token · 桥已停用（设置页同步或 tools/provision-token.sh）");
                        }
                        try{Thread.sleep(10000);}catch(InterruptedException ignored){}
                        continue;
                    }
                    String hello=HookLink.helloFrame();
                    if(hello==null){
                        try{Thread.sleep(RETRY_MS);}catch(InterruptedException ignored){}
                        continue;
                    }
                    Socket socket=new Socket();
                    socket.setTcpNoDelay(true);
                    socket.connect(new InetSocketAddress(InetAddress.getByName(HOST),PORT),2000);
                    s=new WechatHook.Session(socket);
                    // First frame on every new connection is ALWAYS a synchronous hello.
                    if(!s.write(hello))throw new IOException("hello write failed");
                    drainOutToResend();
                    lastRxAt=lastBeatTxAt=SystemClock.elapsedRealtime();
                    final WechatHook.Session live=s;
                    synchronized(this){session=live;}
                    connected=true;
                    complained=false;
                    XposedBridge.log("鲸鲸: 已连接本地桥 "+HOST+":"+PORT);
                    flushPending();
                    Thread rt=new Thread(()->readLoop(live),"jingjing-hook-read");
                    rt.setDaemon(true);
                    rt.start();
                    writeLoop(live);
                }catch(Throwable t){
                    if(!complained){complained=true;XposedBridge.log("鲸鲸: 本地桥连接失败 "+t.getClass().getSimpleName()+" · 每 "+RETRY_MS+"ms 重试");}
                }finally{
                    if(s!=null){
                        s.markClosed();
                        HookLink.closeQuietly(s.socket);
                        synchronized(this){if(session==s){session=null;connected=false;}}
                    }
                }
                try{Thread.sleep(RETRY_MS);}catch(InterruptedException ignored){}
            }
        }

        /** Sole writer for this socket; re-parks failed msg/img frames instead of dropping them. */
        void writeLoop(WechatHook.Session s){
            try{
                while(!s.closed){
                    long now=SystemClock.elapsedRealtime();
                    if(connected&&now-lastBeatTxAt>=20000L){
                        lastBeatTxAt=now;
                        String beat=HookLink.helloFrame();
                        if(beat!=null&&!s.write(beat)){
                            XposedBridge.log("鲸鲸: 本地桥心跳写入失败 · 重建会话");
                            break;
                        }
                    }
                    if(connected&&now-lastRxAt>HEARTBEAT_TIMEOUT_MS){
                        XposedBridge.log("鲸鲸: 本地桥心跳超时 · 重建会话");
                        break;
                    }
                    Outbound item=out.poll(100,TimeUnit.MILLISECONDS); // 100ms 轮询：入队后尽快发出，缩短进站延迟
                    if(item==null)continue;
                    if(!s.write(item.frame)){
                        if(item.resendId!=null)parkResend(item.resendId,item.frame,item.at);
                        XposedBridge.log("鲸鲸: 本地桥写入失败 · 重建会话");
                        break;
                    }
                }
            }catch(InterruptedException ignored){
            }finally{
                s.markClosed();
            }
        }

        /** Retires the socket immediately on EOF/error so writeLoop wakes up and reconnects. */
        void readLoop(WechatHook.Session s){
            try{
                String line;
                while((line=s.readMessage())!=null){
                    if(!line.isEmpty()){
                        lastRxAt=SystemClock.elapsedRealtime();
                        HookLink.handle(line);
                    }
                }
            }catch(Throwable ignored){
            }finally{
                s.markClosed();
                HookLink.closeQuietly(s.socket);
                boolean current;
                synchronized(this){
                    current=(session==s);
                    if(current){session=null;connected=false;}
                }
                if(current)XposedBridge.log("鲸鲸: 本地桥读取结束 · 重连");
            }
        }
    }
}
